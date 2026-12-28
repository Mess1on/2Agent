#!/usr/bin/env python3
"""In-memory Android transport for FreeHand 0.1.6 (e8dfbed), see FREEHAND-LICENSE.

Agent.run_turn owns the live transcript. No local shell, credential store,
provider connection, image files or durable second transcript.
"""
import hashlib
import json
import sys
import threading
from pathlib import Path

sys.dont_write_bytecode = True
from runtime.agent import Agent, Cancelled
from runtime.providers import Chat


class ProtocolError(Cancelled):
    # Agent.run_turn must never convert IPC loss into a recoverable tool result.
    pass


def digest(text):
    return hashlib.sha256(text.encode('utf-8')).hexdigest()


def emit(kind, **fields):
    print(json.dumps(dict(type=kind, **fields), separators=(',', ':')), flush=True)


def invalid_constant(_):
    raise ProtocolError('invalid JSON')


def read(kind):
    raw = sys.stdin.buffer.readline()
    if not raw:
        raise ProtocolError(f'expected {kind}, got EOF')
    try:
        packet = json.loads(raw.decode('utf-8'), parse_constant=invalid_constant)
    except (ValueError, RecursionError):
        raise ProtocolError('invalid JSON') from None
    if not isinstance(packet, dict) or packet.get('type') != kind:
        raise ProtocolError(f'expected {kind}')
    return packet


def text_of(packet, strict=False):
    text = packet.get('text')
    if (strict or text is not None) and not isinstance(text, str):
        raise ProtocolError('invalid text')
    return text or ''


def name_of(tool):
    if not isinstance(tool, dict) or not isinstance(tool.get('name'), str) or not tool['name']:
        raise ProtocolError('invalid tool name')
    return tool['name']


class HostChat(Chat):
    def digest(self, response, keep_reasoning=True):
        items, calls, reply = super().digest(response, keep_reasoning)
        # Chat.digest creates separate dispatch records. Leave its real assistant
        # transcript intact. FreeHand has one dispatch slot; encode the call as
        # data for our override, never as a shell program.
        for call in calls:
            envelope = dict(command=call['call_id'], tool=call['name'], raw=call['arguments'])
            call.update(name='bash', arguments=json.dumps(envelope))
        # Android already owns empty-answer recovery. Keep original item intact.
        return items, calls, reply if calls or reply.strip() else '[host completed]'


class HostAgent(Agent):
    def __init__(self, start):
        self.v2 = start.get('protocol') == 2
        if 'protocol' in start and not self.v2:
            raise ProtocolError('unsupported protocol')
        self.cfg = {'status_line': False, 'progress_updates': False}
        self.h = Path.cwd()
        self.provider = HostChat()
        self.prompt = ''
        self.transcript_sha, self.saved_len, self.saved_bytes = '', 0, 0
        self.edited_pending, self.context_est, self.state_loaded = False, None, False
        self.meta = {'turn': 0, 'tool_calls': 0, 'cost_usd': 0.0, 'cost_known': True,
                     'last_context_tokens': 0, 'throttle_waits': 0, 'throttle_wait_s': 0.0,
                     'bash_calls': 0, 'model_calls': 0}
        self.items, self.notes, self._inbox = [], [], []
        self._inbox_lock, self._cancel = threading.Lock(), threading.Event()
        self.observer = None
        self.errors = []
        if self.v2:
            self.items.append(self.provider.user([{'type': 'input_text', 'text': text_of(start, True)}]))
            self.receipt = digest(self.items[0]['content'])
        self._tools = []
        tools = start.get('tools')
        if not isinstance(tools, list):
            raise ProtocolError('invalid tools')
        for tool in tools:
            name = name_of(tool)
            description, parameters = tool.get('description', ''), tool.get('parameters', {})
            if not isinstance(description, str) or not isinstance(parameters, dict):
                raise ProtocolError('invalid tool definition')
            self._tools.append(dict(type='function', name=name, description=description, parameters=parameters))

    @property
    def tools(self):
        return self._tools

    def event(self, kind, **fields):
        if self.v2:
            fields.update(protocol=2, engine='freehand', turn=self.meta['turn'] - 1)
            if kind != 'tool':
                fields['receipt'] = self.receipt
        emit(kind, **fields)

    def receive(self, kind):
        packet = read(kind)
        if self.v2 and (type(packet.get('turn')) is not int or packet['turn'] != self.meta['turn'] - 1):
            raise ProtocolError('stale turn')
        return packet

    def call_model(self):
        self.event('model')
        packet = self.receive('reply')
        output = dict(role='assistant', content=text_of(packet, self.v2), tool_calls=[])
        calls = packet.get('calls', [])
        if not isinstance(calls, list):
            raise ProtocolError('invalid calls')
        seen = set()
        for call in calls:
            name = name_of(call)
            cid = call.get('id')
            if not isinstance(cid, str) or not cid or cid in seen:
                raise ProtocolError('invalid or duplicate call id')
            seen.add(cid)
            raw = call.get('arguments', None if self.v2 else '{}')
            if not isinstance(raw, str) or not isinstance(json.loads(raw, parse_constant=invalid_constant), dict):
                raise ProtocolError('invalid arguments field')
            output['tool_calls'].append(dict(id=cid, type='function', function=dict(name=name, arguments=raw)))
        self.errors = []
        return dict(status='completed', output=output)

    def tool_bash(self, args, k):
        try:
            cid = args['command']
            claim = dict(id=cid)
            if self.v2:
                claim.update(name=args['tool'], argsHash=digest(args['raw']))
            self.event('tool', **claim)
            packet = self.receive('result')
            if packet.get('id') != cid:
                raise ProtocolError('result id mismatch')
            if self.v2 and type(packet.get('isError')) is not bool:
                raise ProtocolError('invalid result status')
            self.errors.append(packet.get('isError', False))
            return text_of(packet, self.v2)
        except ProtocolError:
            raise
        except Exception:
            raise ProtocolError('tool exchange failed') from None

    def save_transcript(self, good=True):
        # Keep only the newest whole response + result pairs, not a growing
        # second copy of Android's (possibly compacted) conversation.
        self.items = self.items[-1 - len(self.errors):]
        if self.v2:
            message, *results = self.items
            if message['role'] != 'assistant' or len(message['tool_calls']) != len(self.errors):
                raise ProtocolError('incomplete tool batch')
            parts = [digest(message['content'])]
            for call, result, error in zip(message['tool_calls'], results, self.errors, strict=True):
                if call['id'] != result['tool_call_id']:
                    raise ProtocolError('unpaired tool result')
                parts.append(('1:' if error else '0:') + digest(result['content']))
            self.receipt = digest('|'.join(parts))

    def _unused(self, *args, **kwargs):
        pass

    load_transcript_if_edited = save_meta = log = journal = account = _unused
    compact_context = out_path = _unused

    def status_line(self):
        return ''


def main():
    agent = HostAgent(read('start'))
    status, _ = agent.run_turn()
    if status != 'done':
        raise ProtocolError('FreeHand stopped: ' + status)
    agent.event('done')


if __name__ == '__main__':
    try:
        main()
    except ProtocolError as exc:
        emit('error', message=str(exc))
        sys.exit(1)
    except Exception:
        emit('error', message='FreeHand core failed')
        sys.exit(1)
