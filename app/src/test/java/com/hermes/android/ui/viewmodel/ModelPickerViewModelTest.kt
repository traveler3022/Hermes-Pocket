package com.hermes.android.ui.viewmodel

import android.content.Context
import android.content.SharedPreferences
import com.hermes.android.domain.config.ModelSlots
import com.hermes.android.domain.session.ChatSessions
import com.hermes.android.gateway.GatewayClient
import com.hermes.android.gateway.GatewayException
import com.hermes.android.gateway.GatewayMethods
import com.hermes.android.runtime.ServerIdentity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModelPickerViewModelTest {

    private val modelA = ModelOption("openrouter", "anthropic/claude-sonnet-4", "anthropic/claude-sonnet-4", false)
    private val modelB = ModelOption("openai", "gpt-5", "gpt-5", false)
    private val modelC = ModelOption("anthropic", "claude-opus-4", "claude-opus-4", false)

    private val catalogA = ModelCatalog(listOf(modelA, modelB), modelA.modelId, modelA.provider)
    private val catalogB = ModelCatalog(listOf(modelC), modelC.modelId, modelC.provider)

    private lateinit var switcher: ModelSwitcher
    private lateinit var serverChanges: MutableSharedFlow<String>
    private lateinit var currentServer: String
    private lateinit var servers: ServerIdentity
    private lateinit var context: Context

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        switcher = mockk(relaxed = true)
        currentServer = "remote:https://a"
        serverChanges = MutableSharedFlow(extraBufferCapacity = 4)
        servers = mockk {
            every { current() } answers { currentServer }
            every { changes } returns serverChanges
        }
        val prefs = mockk<SharedPreferences>(relaxed = true) {
            every { getString(any(), any()) } returns null
            every { contains(any()) } returns false
        }
        context = mockk {
            every { getSharedPreferences(any(), any()) } returns prefs
        }
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun createViewModel(): ModelPickerViewModel =
        ModelPickerViewModel(switcher, servers, context)

    @Test
    fun `initial load fetches without refresh flag and does not turn on refreshing`() = runTest {
        coEvery { switcher.loadCatalog(null, false) } returns catalogA

        val vm = createViewModel()

        coVerify(exactly = 1) { switcher.loadCatalog(null, false) }
        coVerify(exactly = 0) { switcher.loadCatalog(any(), true) }
        assertEquals(catalogA.models, vm.uiState.value.models)
        assertFalse(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.refreshing)
    }

    @Test
    fun `reopening within TTL serves cached catalogue without calling gateway again`() = runTest {
        coEvery { switcher.loadCatalog(any(), any()) } returns catalogA
        var fakeNow = 1_000_000L
        val vm = createViewModel()
        vm.nowMs = { fakeNow }

        vm.load("s1")
        fakeNow += ModelPickerViewModel.CATALOG_TTL_MS - 1_000L
        vm.load("s1")
        vm.load("s1")

        coVerify(exactly = 1) { switcher.loadCatalog("s1", false) }
        coVerify(exactly = 0) { switcher.loadCatalog(any(), true) }
    }

    @Test
    fun `reopening after TTL refetches without busting server provider cache`() = runTest {
        coEvery { switcher.loadCatalog(any(), any()) } returns catalogA
        var fakeNow = 1_000_000L
        val vm = createViewModel()
        vm.nowMs = { fakeNow }

        vm.load("s1")
        fakeNow += ModelPickerViewModel.CATALOG_TTL_MS + 1L
        vm.load("s1")

        coVerify(exactly = 2) { switcher.loadCatalog("s1", false) }
        coVerify(exactly = 0) { switcher.loadCatalog(any(), true) }
        assertFalse(vm.uiState.value.refreshing)
    }

    @Test
    fun `switching sessions refetches without refresh flag`() = runTest {
        coEvery { switcher.loadCatalog(any(), any()) } returns catalogA
        var fakeNow = 1_000_000L
        val vm = createViewModel()
        vm.nowMs = { fakeNow }

        vm.load("s1")
        fakeNow += 5_000L
        vm.load("s2")

        coVerify(exactly = 1) { switcher.loadCatalog("s1", false) }
        coVerify(exactly = 1) { switcher.loadCatalog("s2", false) }
        coVerify(exactly = 0) { switcher.loadCatalog(any(), true) }
        assertFalse(vm.uiState.value.refreshing)
    }

    @Test
    fun `manual refresh busts cache with refresh true and shows refreshing spinner while in flight`() = runTest {
        coEvery { switcher.loadCatalog("s1", false) } returns catalogA
        coEvery { switcher.loadCatalog(null, false) } returns catalogA
        val pendingRefresh = CompletableDeferred<ModelCatalog>()
        coEvery { switcher.loadCatalog("s1", true) } coAnswers { pendingRefresh.await() }

        var fakeNow = 1_000_000L
        val vm = createViewModel()
        vm.nowMs = { fakeNow }
        vm.load("s1")

        fakeNow += 2_000L
        vm.refresh("s1")

        assertTrue(vm.uiState.value.isLoading)
        assertTrue(vm.uiState.value.refreshing)

        pendingRefresh.complete(catalogB)

        assertFalse(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.refreshing)
        assertEquals(catalogB.models, vm.uiState.value.models)
        coVerify(exactly = 1) { switcher.loadCatalog("s1", true) }

        // Freshly refreshed catalogue is cached for another TTL window.
        fakeNow += 10_000L
        vm.load("s1")
        coVerify(exactly = 1) { switcher.loadCatalog("s1", false) }
        coVerify(exactly = 1) { switcher.loadCatalog("s1", true) }
    }

    @Test
    fun `manual refresh superseding an in-flight load preserves refreshing state and deduplicates`() = runTest {
        coEvery { switcher.loadCatalog(null, false) } returns catalogA
        val firstLoad = CompletableDeferred<ModelCatalog>()
        val manualRefresh = CompletableDeferred<ModelCatalog>()
        coEvery { switcher.loadCatalog("s1", false) } coAnswers { firstLoad.await() }
        coEvery { switcher.loadCatalog("s1", true) } coAnswers { manualRefresh.await() }

        val vm = createViewModel()
        vm.load("s1")
        assertTrue(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.refreshing)

        // Tap Refresh while the initial session load is still running.
        vm.refresh("s1")
        assertTrue(vm.uiState.value.isLoading)
        assertTrue(vm.uiState.value.refreshing)

        // Repeated refresh or sheet recompose during manual refresh must not cancel or duplicate it.
        vm.refresh("s1")
        vm.load("s1")
        assertTrue(vm.uiState.value.refreshing)

        manualRefresh.complete(catalogB)

        assertFalse(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.refreshing)
        assertEquals(catalogB.models, vm.uiState.value.models)
        coVerify(exactly = 1) { switcher.loadCatalog("s1", false) }
        coVerify(exactly = 1) { switcher.loadCatalog("s1", true) }
    }

    @Test
    fun `selecting a model updates active model without refetching and stays cached on reopen`() = runTest {
        coEvery { switcher.loadCatalog(any(), any()) } returns catalogA
        coEvery { switcher.switch(modelB.provider, modelB.modelId, "s1", "stored-1", false) } returns
            ModelSwitchOutcome.Applied(deferred = false)
        var fakeNow = 1_000_000L
        val vm = createViewModel()
        vm.nowMs = { fakeNow }

        vm.load("s1")
        vm.select(modelB, liveSessionId = "s1", storedSessionId = "stored-1")
        fakeNow += 5_000L
        vm.load("s1")

        assertEquals(modelB.modelId, vm.uiState.value.activeModel)
        assertEquals(modelB.provider, vm.uiState.value.activeProvider)
        coVerify(exactly = 1) { switcher.loadCatalog("s1", false) }
    }

    @Test
    fun `selecting a model updates active model optimistically and rolls back on failure or confirm`() = runTest {
        coEvery { switcher.loadCatalog(any(), any()) } returns catalogA
        val pendingSwitch = CompletableDeferred<ModelSwitchOutcome>()
        coEvery { switcher.switch(modelB.provider, modelB.modelId, "s1", "stored-1", false) } coAnswers {
            pendingSwitch.await()
        }
        val vm = createViewModel()
        vm.load("s1")

        vm.select(modelB, liveSessionId = "s1", storedSessionId = "stored-1")
        // Immediate optimistic label before the gateway answers.
        assertEquals(modelB.modelId, vm.uiState.value.activeModel)
        assertEquals(modelB.provider, vm.uiState.value.activeProvider)
        // Stale session.info while in flight must not flicker back to the old model.
        vm.onSessionModel("s1", modelA.modelId, modelA.provider)
        assertEquals(modelB.modelId, vm.uiState.value.activeModel)

        pendingSwitch.complete(ModelSwitchOutcome.NeedsConfirm("Expensive model"))
        // Rolls back until the user confirms.
        assertEquals(modelA.modelId, vm.uiState.value.activeModel)
        assertEquals(modelA.provider, vm.uiState.value.activeProvider)
    }

    @Test
    fun `switching servers clears cached catalogue and refetches for the new server`() = runTest {
        coEvery { switcher.loadCatalog(null, false) } returns catalogA
        val vm = createViewModel()
        assertEquals(catalogA.models, vm.uiState.value.models)

        val newServerLoad = CompletableDeferred<ModelCatalog>()
        coEvery { switcher.loadCatalog(null, false) } coAnswers { newServerLoad.await() }

        currentServer = "proot_linux"
        serverChanges.tryEmit("proot_linux")

        assertTrue(vm.uiState.value.models.isEmpty())
        assertNull(vm.uiState.value.activeModel)
        assertTrue(vm.uiState.value.isLoading)
        assertFalse(vm.uiState.value.refreshing)

        newServerLoad.complete(catalogB)

        assertEquals(catalogB.models, vm.uiState.value.models)
        assertEquals(catalogB.model, vm.uiState.value.activeModel)
        coVerify(exactly = 2) { switcher.loadCatalog(null, false) }
    }

    @Test
    fun `older gateway rejecting refresh with 4000 retries without refresh param`() = runTest {
        val gateway = mockk<GatewayClient>()
        val seenParams = mutableListOf<Map<String, JsonElement>>()
        val response = buildJsonObject {
            put("model", "anthropic/claude-sonnet-4")
            put("provider", "openrouter")
            put(
                "providers",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("slug", "openrouter")
                            put("name", "OpenRouter")
                            put("models", JsonArray(listOf(JsonPrimitive("anthropic/claude-sonnet-4"))))
                        },
                    ),
                ),
            )
        }
        coEvery { gateway.request(GatewayMethods.MODEL_OPTIONS, any(), any(), any()) } coAnswers {
            @Suppress("UNCHECKED_CAST")
            val params = secondArg<Map<String, JsonElement>>()
            seenParams += params
            if (params.containsKey("refresh")) {
                throw GatewayException("unknown field refresh", code = 4000)
            }
            response
        }
        val realSwitcher = ModelSwitcher(
            gatewayClient = gateway,
            sessionRepository = mockk<ChatSessions>(relaxed = true),
            modelSlots = mockk<ModelSlots>(relaxed = true),
        )

        val catalog = realSwitcher.loadCatalog(liveSessionId = "s1", refresh = true)

        assertEquals(2, seenParams.size)
        assertEquals(JsonPrimitive(true), seenParams[0]["refresh"])
        assertEquals(JsonPrimitive("s1"), seenParams[0]["session_id"])
        assertFalse(seenParams[1].containsKey("refresh"))
        assertEquals(JsonPrimitive("s1"), seenParams[1]["session_id"])
        assertEquals(1, catalog.models.size)
        assertEquals("anthropic/claude-sonnet-4", catalog.model)
    }
}
