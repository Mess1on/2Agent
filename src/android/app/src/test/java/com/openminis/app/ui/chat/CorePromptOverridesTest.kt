package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings › Agent Runtime › 内置提示词: project defaults, per-kernel overrides, helper rule. */
class CorePromptOverridesTest {
    @Test
    fun projectDefaultsStayTheExistingBuiltInPrompts() {
        assertEquals("", CorePrompts.defaultFor(ChatCore.MINIS))
        assertTrue(CorePrompts.defaultFor(ChatCore.FREEHAND).contains("freehand_context"))
        assertTrue(CorePrompts.defaultFor(ChatCore.PI).contains("<rules>"))
        for (core in ChatCore.entries) {
            assertEquals(CorePrompts.section(core, false), CorePrompts.defaultFor(core))
        }
    }

    @Test
    fun missingOrBlankOverrideKeepsTheProjectDefault() {
        for (core in ChatCore.entries) {
            val builtIn = CorePrompts.defaultFor(core)
            assertEquals(builtIn, CorePromptOverrides.resolve(null, builtIn, false))
            assertEquals(builtIn, CorePromptOverrides.resolve("", builtIn, false))
            assertEquals(builtIn, CorePromptOverrides.resolve("   \n\t ", builtIn, false))
        }
    }

    @Test
    fun customPromptReplacesOnlyItsOwnKernelAndEndsWithABlankLine() {
        val custom = "Work as a careful reviewer."
        assertEquals(custom + "\n\n", CorePromptOverrides.resolve("  $custom  \n", "", false))
        assertEquals(custom + "\n\n", CorePromptOverrides.resolve(custom, CorePrompts.defaultFor(ChatCore.FREEHAND), false))
        assertEquals(
            custom + "\n\n",
            CorePromptOverrides.resolve(custom, CorePrompts.defaultFor(ChatCore.PI), false),
        )
        // The other kernels keep their own default text.
        for (core in listOf(ChatCore.MINIS, ChatCore.FREEHAND, ChatCore.PI)) {
            assertEquals(CorePrompts.section(core, false), CorePromptOverrides.resolve(null, CorePrompts.defaultFor(core), false))
        }
    }

    @Test
    fun subAgentHelpersNeverTakeAMainChatOverride() {
        for (core in ChatCore.entries) {
            assertEquals("", CorePromptOverrides.resolve("main chat only", "", true))
            assertEquals(
                CorePrompts.defaultFor(core),
                CorePromptOverrides.resolve("main chat only", CorePrompts.defaultFor(core), true),
            )
        }
    }

    @Test
    fun editorSendPathAndDeepLinkAreWired() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("val profile = CorePromptOverrides.profile("))
        assertTrue(vm.contains("CorePrompts.section(selectedCore.value, isHelper),"))

        val screen = ProductionSources.read("ui/settings/CorePromptsScreen.kt")
        for (marker in listOf(
            "CorePromptOverrides.defaultFor(core)",
            "CorePromptOverrides.saved(context, core)",
            "CorePromptOverrides.save(context, core, text)",
            "CorePromptOverrides.reset(context, core)",
            "CorePromptOverrides.MAX_CHARS",
            "ChatCore.MINIS ->",
            "ChatCore.FREEHAND ->",
            "ChatCore.PI ->",
        )) assertTrue(marker, screen.contains(marker))

        val settings = ProductionSources.read("ui/settings/SettingsScreen.kt")
        assertTrue(settings.contains("onCorePromptsClick"))
        assertTrue(settings.contains("selected = selectedRow == \"CorePrompts\""))

        val nav = ProductionSources.read("ui/navigation/AppNavigation.kt")
        assertTrue(nav.contains("const val CORE_PROMPTS = \"core_prompts\""))
        assertTrue(nav.contains("composable(Routes.CORE_PROMPTS)"))

        val split = ProductionSources.read("ui/navigation/SettingsSplit.kt")
        assertTrue(split.contains("\"CorePrompts\" to Routes.CORE_PROMPTS"))
        assertTrue(split.contains("onCorePromptsClick = row(\"CorePrompts\")"))

        val deepLink = ProductionSources.read("deeplink/DeepLinkHandler.kt")
        assertTrue(deepLink.contains("\"core-prompts\", \"core_prompts\", \"prompts\" -> DeepLinkAction.OpenSettingsScreen(Routes.CORE_PROMPTS)"))
    }
}
