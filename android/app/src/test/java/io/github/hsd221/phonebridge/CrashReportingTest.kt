package io.github.hsd221.phonebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CrashReportingTest {
    private class MemoryStore(
        private var current: CrashReportChoice = CrashReportChoice.UNDECIDED,
        private val saveResult: Boolean = true,
    ) : CrashReportStore {
        val saved = mutableListOf<CrashReportChoice>()
        var reads = 0
        override fun read(): CrashReportChoice {
            reads++
            return current
        }
        override fun save(choice: CrashReportChoice): Boolean {
            saved.add(choice)
            if (!saveResult) return false
            current = choice
            return true
        }
    }

    @Test fun parseChoiceTreatsUnknownValuesAsUndecided() {
        assertEquals(CrashReportChoice.UNDECIDED, CrashReportChoice.from(null))
        assertEquals(CrashReportChoice.UNDECIDED, CrashReportChoice.from(""))
        assertEquals(CrashReportChoice.UNDECIDED, CrashReportChoice.from("undecided"))
        assertEquals(CrashReportChoice.UNDECIDED, CrashReportChoice.from("maybe"))
        assertEquals(CrashReportChoice.ENABLED, CrashReportChoice.from("enabled"))
        assertEquals(CrashReportChoice.DISABLED, CrashReportChoice.from("disabled"))
    }

    @Test fun mainProcessCheckRequiresExactPackageMatch() {
        assertTrue(CrashReporting.isMainProcess("io.github.hsd221.phonebridge", "io.github.hsd221.phonebridge"))
        assertFalse(CrashReporting.isMainProcess("io.github.hsd221.phonebridge:bridge", "io.github.hsd221.phonebridge"))
        assertFalse(CrashReporting.isMainProcess("com.android.shell", "io.github.hsd221.phonebridge"))
        assertFalse(CrashReporting.isMainProcess(null, "io.github.hsd221.phonebridge"))
    }

    @Test fun promptShowsOnlyWhenAvailableAndUndecided() {
        assertTrue(CrashReporting.shouldPrompt(available = true, choice = CrashReportChoice.UNDECIDED))
        assertFalse(CrashReporting.shouldPrompt(available = true, choice = CrashReportChoice.ENABLED))
        assertFalse(CrashReporting.shouldPrompt(available = true, choice = CrashReportChoice.DISABLED))
        assertFalse(CrashReporting.shouldPrompt(available = false, choice = CrashReportChoice.UNDECIDED))
        assertFalse(CrashReporting.shouldPrompt(available = false, choice = CrashReportChoice.ENABLED))
    }

    @Test fun initializeIfEnabledRespectsAvailabilityProcessAndChoice() {
        val enabledCalls = mutableListOf<Boolean>()
        val undecidedStore = MemoryStore(CrashReportChoice.UNDECIDED)
        val disabledStore = MemoryStore(CrashReportChoice.DISABLED)
        val unavailableStore = MemoryStore(CrashReportChoice.ENABLED)
        val subProcessStore = MemoryStore(CrashReportChoice.ENABLED)
        val enabledStore = MemoryStore(CrashReportChoice.ENABLED)

        CrashReporting.initializeIfEnabled(true, true, undecidedStore) { enabledCalls.add(it) }
        CrashReporting.initializeIfEnabled(true, true, disabledStore) { enabledCalls.add(it) }
        CrashReporting.initializeIfEnabled(false, true, unavailableStore) { enabledCalls.add(it) }
        CrashReporting.initializeIfEnabled(true, false, subProcessStore) { enabledCalls.add(it) }
        CrashReporting.initializeIfEnabled(true, true, enabledStore) { enabledCalls.add(it) }

        assertEquals(0, unavailableStore.reads)
        assertEquals(0, subProcessStore.reads)
        assertEquals(listOf(false), enabledCalls)
    }

    @Test(expected = IllegalArgumentException::class)
    fun applyChoiceRejectsUndecided() {
        CrashReporting.applyChoice(
            choice = CrashReportChoice.UNDECIDED,
            store = MemoryStore(),
            available = true,
            mainProcess = true,
            enable = {},
            disable = {},
        )
    }

    @Test fun applyChoiceRejectsUndecidedWhenUnavailableOrNotMainProcess() {
        for ((available, mainProcess) in listOf(false to true, true to false)) {
            val store = MemoryStore(CrashReportChoice.UNDECIDED)
            var calls = 0
            try {
                CrashReporting.applyChoice(
                    choice = CrashReportChoice.UNDECIDED,
                    store = store,
                    available = available,
                    mainProcess = mainProcess,
                    enable = { calls++ },
                    disable = { calls++ },
                )
                fail("Expected IllegalArgumentException for available=$available, mainProcess=$mainProcess")
            } catch (_: IllegalArgumentException) {
                assertTrue(store.saved.isEmpty())
                assertEquals(CrashReportChoice.UNDECIDED, store.read())
                assertEquals(0, calls)
            }
        }
    }

    @Test fun saveFailureDoesNotTouchBackend() {
        val store = MemoryStore(CrashReportChoice.UNDECIDED, saveResult = false)
        var calls = 0
        assertFalse(
            CrashReporting.applyChoice(
                choice = CrashReportChoice.ENABLED,
                store = store,
                available = true,
                mainProcess = true,
                enable = { calls++ },
                disable = { calls++ },
            ),
        )
        assertEquals(listOf(CrashReportChoice.ENABLED), store.saved)
        assertEquals(CrashReportChoice.UNDECIDED, store.read())
        assertEquals(0, calls)
    }

    @Test fun disablingFromUndecidedOrDisabledPersistsAndDisablesBackend() {
        val events = mutableListOf<String>()
        val store = MemoryStore(CrashReportChoice.UNDECIDED)
        assertTrue(
            CrashReporting.applyChoice(
                choice = CrashReportChoice.DISABLED,
                store = store,
                available = true,
                mainProcess = true,
                enable = { clear -> events.add("enable:$clear") },
                disable = { events.add("disable") },
            ),
        )
        assertTrue(
            CrashReporting.applyChoice(
                choice = CrashReportChoice.DISABLED,
                store = store,
                available = true,
                mainProcess = true,
                enable = { clear -> events.add("enable:$clear") },
                disable = { events.add("disable") },
            ),
        )
        assertEquals(listOf(CrashReportChoice.DISABLED, CrashReportChoice.DISABLED), store.saved)
        assertEquals(CrashReportChoice.DISABLED, store.read())
        assertEquals(listOf("disable", "disable"), events)
    }

    @Test fun enablingClearsPendingOnlyOnTransitionIntoEnabled() {
        val events = mutableListOf<String>()
        val store = MemoryStore(CrashReportChoice.UNDECIDED)
        assertTrue(
            CrashReporting.applyChoice(
                choice = CrashReportChoice.ENABLED,
                store = store,
                available = true,
                mainProcess = true,
                enable = { clear -> events.add("enable:$clear") },
                disable = { events.add("disable") },
            ),
        )
        assertTrue(
            CrashReporting.applyChoice(
                choice = CrashReportChoice.ENABLED,
                store = store,
                available = true,
                mainProcess = true,
                enable = { clear -> events.add("enable:$clear") },
                disable = { events.add("disable") },
            ),
        )
        assertTrue(
            CrashReporting.applyChoice(
                choice = CrashReportChoice.DISABLED,
                store = store,
                available = true,
                mainProcess = true,
                enable = { clear -> events.add("enable:$clear") },
                disable = { events.add("disable") },
            ),
        )
        assertTrue(
            CrashReporting.applyChoice(
                choice = CrashReportChoice.ENABLED,
                store = store,
                available = true,
                mainProcess = true,
                enable = { clear -> events.add("enable:$clear") },
                disable = { events.add("disable") },
            ),
        )
        assertEquals(listOf("enable:true", "enable:false", "disable", "enable:true"), events)
    }

    @Test fun backendIsSkippedWhenUnavailableOrNotMainProcess() {
        var calls = 0
        for (choice in listOf(CrashReportChoice.ENABLED, CrashReportChoice.DISABLED)) {
            for ((available, mainProcess) in listOf(false to true, true to false)) {
                val store = MemoryStore()
                assertTrue(
                    CrashReporting.applyChoice(
                        choice = choice,
                        store = store,
                        available = available,
                        mainProcess = mainProcess,
                        enable = { calls++ },
                        disable = { calls++ },
                    ),
                )
                assertEquals(listOf(choice), store.saved)
            }
        }
        assertEquals(0, calls)
    }
}
