import {test} from 'node:test';
import {createHash} from 'node:crypto';
import {strict as assert} from 'node:assert';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {setTimeout as pause} from 'node:timers/promises';
import {fileURLToPath} from 'node:url';
import {join} from 'node:path';
import {createInterface} from 'node:readline';

const root = fileURLToPath(new URL('../src/android/app/src/main/assets/cores/',import.meta.url));
import {mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
const cwd = mkdtempSync(join(tmpdir(),'twoagent-test-'));
process.on('exit',()=>rmSync(cwd,{recursive:true,force:true}));
const tool = id=>({type:'tool',id});
const model = {type:'model'};
const start = {type:'start',tools:[{name:'bash',description:'中文',parameters:{type:'object',required:['x']}}]};
const ids = ['一', '二😀', 'x\n"\r\u0000'];
const reply = {type:'reply',text:null,calls:ids.map((id,i)=>({name:['bash','__proto__','constructor'][i],id,arguments:'{}'}))};
const answer = {type:'reply',text:'',calls:[]};
const result = (id,text='')=>({type:'result',id,text});
for (const [exe,...args] of [['python3','-B','-s','-u',join(root,'freehand.py')],['node', join(root,'pi.mjs')]]) {
  function run(t) {
    const child=spawn(exe,args,{cwd,env:{PATH:process.env.PATH,HOME:cwd},stdio:'pipe'});
    t.after(()=>{if(child.exitCode===null) child.kill('SIGKILL')});
    const closed=once(child,'close');
    const events=[];
    let errors='';
    child.stderr.on('data',data=>errors+=data);
    const lines=createInterface({input:child.stdout,crlfDelay:Infinity});
    lines.on('line',line=>events.push(JSON.parse(line)));
    const send=o=>child.stdin.write(JSON.stringify(o)+'\n');
    const expect=async expected=>{
      for(let i=0;!events.length && i<300;i++) await pause(5);
      assert.deepEqual(events.shift(),expected);
    };
    async function finish(code){
      assert.deepEqual(await closed,[code,null]); // deliberately keep stdin open
      assert.equal(errors,'');
    }
    return {child,send,expect,events,finish};
  }
  test(exe+' interactive one model or tool at a time, no EOF needed',{timeout:12000}, async t=>{
    const {child,send,expect,events,finish}=run(t);
    const startBuf=Buffer.from(JSON.stringify(start)+'\r\n');
    const split=startBuf.indexOf('中')+1;
    child.stdin.write(startBuf.subarray(0,split));
    await pause(80); assert.deepEqual(events,[]);
    child.stdin.write(startBuf.subarray(split));
    await expect(model);
    for(let turn=0;turn<2;turn++) {
      send(reply);
      for (const id of ids){
        await expect(tool(id));
        await pause(35); assert.deepEqual(events,[]);
        send(result(id,'回执\r\n😀'));
      }
      await expect(model);
    }
    send(answer);
    await finish(0); assert.deepEqual(events,[{type:'done'}]);
  });
  test(exe+' mismatched result stops immediately',{timeout:5000},async t=>{
    const {send,expect,events,finish}=run(t);
    send(start); await expect(model); send(reply); await expect(tool(ids[0]));
    send(result(ids[1])); await finish(1);
    assert.equal(events.length,1);assert.equal(events[0].type,'error');assert.ok(events[0].message);
  });
  const hash = s => createHash('sha256').update(s).digest('hex');
  const engine = exe === 'node' ? 'pi' : 'freehand';
  const tag = (type,turn=0) => ({type,protocol:2,engine,turn});
  const request = {...start,protocol:2,text:'宿主输入\r\n😀'};
  const first = {...tag('model'),receipt:hash(request.text)};
  const calls = ids.map((id,i)=>({name:i?'read':'bash',id,
    arguments:JSON.stringify({command:'not executed',nested:[i,'中文\n\u0000']})}));
  const claim = (c,turn=0) => ({...tag('tool',turn),name:c.name,id:c.id,argsHash:hash(c.arguments)});
  test(exe+' v2 real transcript, recovery, repeated ids in new batches',{timeout:15000},async t=>{
    const {send,expect,finish,events}=run(t);
    send(request); await expect(first);
    for(let turn=0;turn<3;turn++) {
      const text='正在检查'+turn, receipts=[hash(text)];
      send({type:'reply',text,calls,turn});
      for(const [i,call] of calls.entries()) {
        await expect(claim(call,turn));
        const output='结果 😀\r\n'.repeat(i===1?12000:1)+turn, isError=i===0;
        send({...result(call.id,output),turn,isError});
        receipts.push((isError?'1:':'0:')+hash(output));
      }
      await expect({...tag('model',turn+1),receipt:hash(receipts.join('|'))});
    }
    send({...answer,text:'完成',turn:3}); await finish(0);
    assert.deepEqual(events,[{...tag('done',3),receipt:hash(hash('完成'))}]);
  });
  for(const [name,change] of [
    ['duplicate',r=>r.calls.push(calls[0])],
    ['stale',r=>r.turn=1],
    ['bad args',r=>r.calls[2]={...calls[2],arguments:'[1]'}],
  ]) test(exe+' v2 reject '+name+' before any claim',{timeout:5000},async t=>{
    const {send,expect,finish,events}=run(t);
    send(request);await expect(first);
    const r={type:'reply',text:'not-for-stdout',calls:[...calls],turn:0};
    change(r);send(r);await finish(1);
    assert.deepEqual(events.map(e=>e.type),['error']);
    assert.ok(!JSON.stringify(events).includes('not-for-stdout'));
  });
  test(exe+' v2 cancel a batch on stale result',{timeout:5000},async t=>{
    const {send,expect,finish,events}=run(t);
    send(request);await expect(first);send({type:'reply',text:'',calls,turn:0});
    await expect(claim(calls[0]));
    send({...result(ids[0],'must-not-replay'),turn:1,isError:false});
    await finish(1);assert.deepEqual(events.map(e=>e.type),['error']);
  });
  test(exe+' EOF while waiting for host',{timeout:5000},async t=>{
    const {send,expect,events,finish,child}=run(t);
    send(start); await expect(model); child.stdin.end(); await finish(1);
    assert.equal(events.length,1);assert.equal(events[0].type,'error');assert.ok(events[0].message);
  });
}
