package com.hermes.android.gateway

import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for Hermes v1.0.0 canonical session authority wire translation
 * ([CanonicalGatewayProtocol]) and canonical event handling in [OkHttpGatewayClient].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CanonicalGatewayProtocolTest {

    private data class WireCall(
        val method: String,
        val params: Map<String, JsonElement>,
        val track: Boolean,
    )

    private fun canonicalProtocol(vararg uuids: String): CanonicalGatewayProtocol {
        var i = 0
        val ids = if (uuids.isEmpty()) arrayOf("uuid-1", "uuid-2", "uuid-3", "uuid-4") else uuids
        return CanonicalGatewayProtocol { ids[i++ % ids.size] }.apply {
            onGatewayReady(buildJsonObject { put("session_authority", true) })
        }
    }

    @Test
    fun `gateway ready without session_authority keeps legacy mode`() {
        val proto = CanonicalGatewayProtocol()
        proto.onGatewayReady(buildJsonObject { put("change_events", true) })
        assertFalse(proto.isCanonical)

        proto.onGatewayReady(buildJsonObject { put("session_authority", true) })
        assertTrue(proto.isCanonical)

        proto.reset()
        assertFalse(proto.isCanonical)
    }

    @Test
    fun `session list merges live and paginated stored scopes preserving picker fields and running flag`() = runTest {
        val proto = canonicalProtocol()
        val calls = mutableListOf<WireCall>()

        val result = proto.execute(
            method = GatewayMethods.SESSION_LIST,
            params = mapOf("limit" to JsonPrimitive(350)),
            currentSessionId = null,
        ) { method, params, track ->
            calls += WireCall(method, params, track)
            when (params["scope"]?.jsonPrimitive?.contentOrNull) {
                "live" -> buildJsonObject {
                    put("scope", "live")
                    put(
                        "sessions",
                        buildJsonArray {
                            add(buildJsonObject { put("id", "live-1"); put("started_at", 300.0); put("running", true) })
                        },
                    )
                }
                "stored" -> when (params["cursor"]?.jsonPrimitive?.contentOrNull) {
                    null -> buildJsonObject {
                        put("scope", "stored")
                        put("next_cursor", "cur-2")
                        put(
                            "sessions",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("id", "live-1")
                                        put("started_at", 300.0)
                                        put("running", false)
                                        put("preview", "hello preview")
                                    },
                                )
                                add(buildJsonObject { put("id", "old-1"); put("started_at", 200.0); put("running", false) })
                            },
                        )
                    }
                    else -> buildJsonObject {
                        put("scope", "stored")
                        put(
                            "sessions",
                            buildJsonArray {
                                add(buildJsonObject { put("id", "old-2"); put("started_at", 100.0); put("running", false) })
                            },
                        )
                    }
                }
                else -> error("unexpected scope")
            }
        } as JsonObject

        // Page limits clamped to 200; live skips picker=true while stored sets picker=true.
        assertEquals(3, calls.size)
        val liveCall = calls.first { it.params["scope"]?.jsonPrimitive?.contentOrNull == "live" }
        val storedCalls = calls.filter { it.params["scope"]?.jsonPrimitive?.contentOrNull == "stored" }
        assertEquals(200, liveCall.params["limit"]?.jsonPrimitive?.intOrNull)
        assertNull(liveCall.params["picker"])
        assertEquals(2, storedCalls.size)
        assertEquals(true, storedCalls[0].params["picker"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("cur-2", storedCalls[1].params["cursor"]?.jsonPrimitive?.contentOrNull)

        val rows = result["sessions"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("live-1", "old-1", "old-2"), rows.map { it["id"]!!.jsonPrimitive.content })
        assertEquals(true, rows[0]["running"]!!.jsonPrimitive.booleanOrNull)
        assertEquals("hello preview", rows[0]["preview"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `session list default page limit stops after first stored page even with next_cursor`() = runTest {
        val proto = canonicalProtocol()
        val calls = mutableListOf<WireCall>()

        val result = proto.execute(
            method = GatewayMethods.SESSION_LIST,
            params = emptyMap(),
            currentSessionId = null,
        ) { method, params, track ->
            calls += WireCall(method, params, track)
            when (params["scope"]?.jsonPrimitive?.contentOrNull) {
                "live" -> buildJsonObject { put("sessions", buildJsonArray {}) }
                "stored" -> buildJsonObject {
                    put("next_cursor", "cur-2")
                    put(
                        "sessions",
                        buildJsonArray {
                            repeat(200) { i ->
                                add(buildJsonObject { put("id", "s-$i"); put("started_at", (200 - i).toDouble()) })
                            }
                        },
                    )
                }
                else -> error("unexpected scope")
            }
        } as JsonObject

        assertEquals(2, calls.size)
        assertEquals(200, result["sessions"]!!.jsonArray.size)
    }

    @Test
    fun `session list title lookup passes through without scope or picker`() = runTest {
        val proto = canonicalProtocol()
        val calls = mutableListOf<WireCall>()

        proto.execute(
            method = GatewayMethods.SESSION_LIST,
            params = mapOf("title" to JsonPrimitive("Bot Chat"), "include_hidden" to JsonPrimitive(true)),
            currentSessionId = null,
        ) { method, params, track ->
            calls += WireCall(method, params, track)
            buildJsonObject { put("sessions", buildJsonArray {}) }
        }

        assertEquals(1, calls.size)
        assertFalse("scope" in calls[0].params)
        assertFalse("picker" in calls[0].params)
        assertEquals("Bot Chat", calls[0].params["title"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `session create translates legacy source and options and records fences`() = runTest {
        val proto = canonicalProtocol("req-create-1")
        val calls = mutableListOf<WireCall>()

        val result = proto.execute(
            method = GatewayMethods.SESSION_CREATE,
            params = mapOf(
                "source" to JsonPrimitive(SessionSource.CHAT),
                "reasoning_effort" to JsonPrimitive("high"),
                "fast" to JsonPrimitive(true),
                "close_on_disconnect" to JsonPrimitive(false),
                "cols" to JsonPrimitive(80),
            ),
            currentSessionId = null,
        ) { method, params, track ->
            calls += WireCall(method, params, track)
            buildJsonObject {
                put("session_id", "local-abc")
                put("stored_session_id", "local-abc")
                put("revision", 2)
                put("execution_generation", 4)
                put("subscription_id", "sub-1")
            }
        } as JsonObject

        assertEquals(1, calls.size)
        val wire = calls[0].params
        assertEquals("gui", wire["source"]?.jsonPrimitive?.contentOrNull)
        assertEquals("high", wire["reasoning"]?.jsonPrimitive?.contentOrNull)
        assertEquals("priority", wire["service_tier"]?.jsonPrimitive?.contentOrNull)
        assertEquals("req-create-1", wire["request_id"]?.jsonPrimitive?.contentOrNull)
        assertFalse("reasoning_effort" in wire)
        assertFalse("fast" in wire)
        assertFalse("close_on_disconnect" in wire)
        assertFalse("cols" in wire)
        assertEquals("local-abc", result["session_id"]?.jsonPrimitive?.contentOrNull)

        // Closing immediately after uses the tracked subscription_id via session.detach
        proto.execute(
            method = GatewayMethods.SESSION_CLOSE,
            params = mapOf("session_id" to JsonPrimitive("local-abc")),
            currentSessionId = "local-abc",
        ) { method, params, track ->
            calls += WireCall(method, params, track)
            buildJsonObject { put("detached", true) }
        }
        assertEquals(GatewayMethods.SESSION_DETACH, calls[1].method)
        assertEquals("sub-1", calls[1].params["subscription_id"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `session delete retries once on revision_conflict using server errorData`() = runTest {
        val proto = canonicalProtocol("req-1", "req-2")
        val calls = mutableListOf<WireCall>()

        proto.execute(
            method = GatewayMethods.SESSION_DELETE,
            params = mapOf("session_id" to JsonPrimitive("old-chat")),
            currentSessionId = null,
        ) { method, params, track ->
            calls += WireCall(method, params, track)
            if (calls.size == 1) {
                throw GatewayException(
                    "RPC error 4001: revision_conflict",
                    code = 4001,
                    rpcMessage = "revision_conflict",
                    errorData = buildJsonObject {
                        put("reason", "revision_conflict")
                        put("revision", 7)
                        put("execution_generation", 2)
                    },
                )
            }
            buildJsonObject {
                put("session_id", "old-chat")
                put("operation", "delete")
                put("revision", 8)
                put("execution_generation", 2)
            }
        }

        assertEquals(2, calls.size)
        assertEquals(GatewayMethods.SESSION_MUTATE, calls[0].method)
        assertEquals(0L, calls[0].params["expected_revision"]?.jsonPrimitive?.longOrNull)
        assertEquals(0L, calls[0].params["expected_generation"]?.jsonPrimitive?.longOrNull)
        assertEquals("delete", calls[0].params["operation"]?.jsonPrimitive?.contentOrNull)
        assertEquals(7L, calls[1].params["expected_revision"]?.jsonPrimitive?.longOrNull)
        assertEquals(2L, calls[1].params["expected_generation"]?.jsonPrimitive?.longOrNull)
        assertEquals("req-2", calls[1].params["request_id"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `shell exec borrows a live session id when no current session is open`() = runTest {
        val proto = canonicalProtocol()
        val calls = mutableListOf<WireCall>()

        val res = proto.execute(
            method = GatewayMethods.SHELL_EXEC,
            params = mapOf("command" to JsonPrimitive("echo hi")),
            currentSessionId = null,
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            if (m == GatewayMethods.SESSION_LIST) {
                buildJsonObject {
                    put("sessions", buildJsonArray { add(buildJsonObject { put("id", "live-9") }) })
                }
            } else {
                buildJsonObject { put("stdout", "hi\n"); put("stderr", ""); put("code", 0) }
            }
        } as JsonObject

        assertEquals(2, calls.size)
        assertEquals(GatewayMethods.SESSION_LIST, calls[0].method)
        assertEquals("live", calls[0].params["scope"]?.jsonPrimitive?.contentOrNull)
        assertEquals(GatewayMethods.SHELL_EXEC, calls[1].method)
        assertEquals("live-9", calls[1].params["session_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals(0, res["code"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun `prompt submit splits truncate_before_row_id into rewind mutation then submit`() = runTest {
        val proto = canonicalProtocol("req-rewind", "sub-1")
        val calls = mutableListOf<WireCall>()

        proto.execute(
            method = GatewayMethods.SESSION_RESUME,
            params = mapOf("session_id" to JsonPrimitive("s1")),
            currentSessionId = null,
        ) { _, _, _ ->
            buildJsonObject {
                put("session_id", "s1")
                put("revision", 3)
                put("execution_generation", 1)
                put("subscription_id", "sub-a")
            }
        }

        val reply = proto.execute(
            method = GatewayMethods.PROMPT_SUBMIT,
            params = mapOf(
                "session_id" to JsonPrimitive("s1"),
                "text" to JsonPrimitive("edited text"),
                "truncate_before_row_id" to JsonPrimitive(42L),
                "confirm_truncate" to JsonPrimitive(true),
                "confirm_empty_truncate" to JsonPrimitive(true),
            ),
            currentSessionId = "s1",
        ) { method, params, track ->
            calls += WireCall(method, params, track)
            when (method) {
                GatewayMethods.SESSION_MUTATE -> buildJsonObject {
                    put("session_id", "s1")
                    put("operation", "rewind")
                    put("revision", 4)
                    put("rewound_count", 2)
                }
                GatewayMethods.PROMPT_SUBMIT -> buildJsonObject {
                    put("admission_id", "adm-1")
                    put("status", "queued")
                    putJsonObject("ref") { put("session_id", "s1") }
                }
                else -> error("unexpected method $method")
            }
        } as JsonObject

        assertEquals(2, calls.size)
        assertEquals(GatewayMethods.SESSION_MUTATE, calls[0].method)
        assertEquals("rewind", calls[0].params["operation"]?.jsonPrimitive?.contentOrNull)
        assertEquals(42L, calls[0].params["payload"]?.jsonObject?.get("target_message_id")?.jsonPrimitive?.longOrNull)

        assertEquals(GatewayMethods.PROMPT_SUBMIT, calls[1].method)
        assertFalse("truncate_before_row_id" in calls[1].params)
        assertFalse("confirm_truncate" in calls[1].params)
        assertEquals("sub-1", calls[1].params["submission_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals("s1", reply["session_id"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `usage translates session stats counters to legacy aliases`() = runTest {
        val proto = canonicalProtocol()
        val calls = mutableListOf<WireCall>()

        val res = proto.execute(
            method = GatewayMethods.SESSION_USAGE,
            params = mapOf("session_id" to JsonPrimitive("s1")),
            currentSessionId = "s1",
        ) { method, params, track ->
            calls += WireCall(method, params, track)
            buildJsonObject {
                put("api_calls", 5)
                put("input_tokens", 1200)
                put("output_tokens", 300)
                put("total_tokens", 1500)
            }
        } as JsonObject

        assertEquals(GatewayMethods.SESSION_STATS, calls.single().method)
        assertEquals(5, res["calls"]?.jsonPrimitive?.intOrNull)
        assertEquals(1200, res["input"]?.jsonPrimitive?.intOrNull)
        assertEquals(300, res["output"]?.jsonPrimitive?.intOrNull)
        assertEquals(1500, res["total"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun `branch compress archive rename move and undo translate to canonical session mutate`() = runTest {
        val proto = canonicalProtocol("r1", "r2", "r3", "r4", "r5", "r6")
        val calls = mutableListOf<WireCall>()

        proto.execute(GatewayMethods.SESSION_RESUME, mapOf("session_id" to JsonPrimitive("s1")), null) { _, _, _ ->
            buildJsonObject { put("session_id", "s1"); put("revision", 1); put("execution_generation", 2) }
        }

        val branched = proto.execute(
            GatewayMethods.SESSION_BRANCH,
            mapOf("session_id" to JsonPrimitive("s1")),
            "s1",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject { put("session_id", "s1"); put("branched_session_id", "s2"); put("copied_messages", 4); put("revision", 2) }
        } as JsonObject
        assertEquals("s2", branched["session_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals("branch", calls.last().params["operation"]?.jsonPrimitive?.contentOrNull)

        val compressed = proto.execute(
            GatewayMethods.SESSION_COMPRESS,
            mapOf("session_id" to JsonPrimitive("s1"), "focus_topic" to JsonPrimitive("auth")),
            "s1",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject { put("session_id", "s1"); put("summary", "done"); put("revision", 3); put("execution_generation", 3) }
        } as JsonObject
        assertEquals("compressed", compressed["status"]?.jsonPrimitive?.contentOrNull)
        assertEquals("auth", calls.last().params["payload"]?.jsonObject?.get("focus")?.jsonPrimitive?.contentOrNull)

        proto.execute(GatewayMethods.SESSION_ARCHIVE, mapOf("session_id" to JsonPrimitive("s1"), "archived" to JsonPrimitive(true)), "s1") { m, p, t ->
            calls += WireCall(m, p, t); buildJsonObject { put("session_id", "s1"); put("revision", 4) }
        }
        assertEquals("archive", calls.last().params["operation"]?.jsonPrimitive?.contentOrNull)

        proto.execute(GatewayMethods.SESSION_TITLE, mapOf("session_id" to JsonPrimitive("s1"), "title" to JsonPrimitive("New Name")), "s1") { m, p, t ->
            calls += WireCall(m, p, t); buildJsonObject { put("session_id", "s1"); put("revision", 5) }
        }
        assertEquals("rename", calls.last().params["operation"]?.jsonPrimitive?.contentOrNull)

        proto.execute(GatewayMethods.SESSION_WORKSPACE_MOVE, mapOf("session_key" to JsonPrimitive("s1"), "cwd" to JsonPrimitive("/work")), "s1") { m, p, t ->
            calls += WireCall(m, p, t); buildJsonObject { put("session_id", "s1"); put("revision", 6); put("execution_generation", 4) }
        }
        assertEquals("workspace", calls.last().params["operation"]?.jsonPrimitive?.contentOrNull)
        assertEquals("/work", calls.last().params["payload"]?.jsonObject?.get("cwd")?.jsonPrimitive?.contentOrNull)

        val undone = proto.execute(GatewayMethods.SESSION_UNDO, mapOf("session_id" to JsonPrimitive("s1")), "s1") { m, p, t ->
            calls += WireCall(m, p, t)
            if (m == GatewayMethods.SESSION_HISTORY) {
                buildJsonObject {
                    put("messages", buildJsonArray {
                        add(buildJsonObject { put("role", "user"); put("row_id", 10) })
                        add(buildJsonObject { put("role", "assistant"); put("row_id", 11) })
                    })
                }
            } else {
                buildJsonObject { put("session_id", "s1"); put("rewound_count", 2); put("revision", 7) }
            }
        } as JsonObject
        assertEquals(2, undone["removed"]?.jsonPrimitive?.intOrNull)
        assertEquals("rewind", calls.last().params["operation"]?.jsonPrimitive?.contentOrNull)
        assertEquals(10L, calls.last().params["payload"]?.jsonObject?.get("target_message_id")?.jsonPrimitive?.longOrNull)
    }

    @Test
    fun `approval request and settled events are parsed and approval respond sends canonical params`() = runTest {
        val client = OkHttpGatewayClient(OkHttpClient(), Json { ignoreUnknownKeys = true }, StdioGatewayHub(), mockk(relaxed = true))
        val handleMessage = OkHttpGatewayClient::class.java
            .getDeclaredMethod("handleMessage", String::class.java, Function1::class.java)
            .apply { isAccessible = true }

        val got = mutableListOf<GatewayEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { client.events.toList(got) }

        val ready = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "event")
            putJsonObject("params") {
                put("type", "gateway.ready")
                putJsonObject("payload") { put("session_authority", true) }
            }
        }
        handleMessage.invoke(client, ready.toString(), { _: Any? -> })

        val approval = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "event")
            putJsonObject("params") {
                put("type", "approval.request")
                put("session_id", "s1")
                put("execution_generation", 5)
                putJsonObject("payload") {
                    put("prompt_id", "prm-9")
                    put("command", "rm -rf /tmp/x")
                    put("description", "delete tmp")
                    put("choices", buildJsonArray { add(JsonPrimitive("once")); add(JsonPrimitive("deny")) })
                }
            }
        }
        handleMessage.invoke(client, approval.toString(), { _: Any? -> })

        val settled = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "event")
            putJsonObject("params") {
                put("type", "approval.settled")
                put("session_id", "s1")
                putJsonObject("payload") { put("prompt_id", "prm-9") }
            }
        }
        handleMessage.invoke(client, settled.toString(), { _: Any? -> })

        val reqEvent = got.filterIsInstance<GatewayEvent.ApprovalRequest>().single()
        assertEquals("prm-9", reqEvent.requestId)
        assertEquals("rm -rf /tmp/x", reqEvent.command)
        assertEquals(listOf("once", "deny"), reqEvent.choices)

        val cancelEvent = got.filterIsInstance<GatewayEvent.RequestCancel>().single()
        assertEquals("prm-9", cancelEvent.requestId)
        assertEquals("approval", cancelEvent.method)

        val proto = canonicalProtocol()
        proto.observeEvent(
            eventType = "approval.request",
            sid = "s1",
            outerParams = buildJsonObject { put("execution_generation", 5) },
            payload = buildJsonObject { put("prompt_id", "prm-9") },
        )
        val sent = mutableListOf<WireCall>()
        proto.execute(
            GatewayMethods.APPROVAL_RESPOND,
            mapOf(
                "session_id" to JsonPrimitive("s1"),
                "request_id" to JsonPrimitive("prm-9"),
                "choice" to JsonPrimitive("once"),
                "all" to JsonPrimitive(false),
            ),
            "s1",
        ) { m, p, t ->
            sent += WireCall(m, p, t)
            buildJsonObject { put("status", "resolved"); put("prompt_id", "prm-9") }
        }
        assertEquals(GatewayMethods.APPROVAL_RESPOND, sent.single().method)
        assertEquals("prm-9", sent.single().params["prompt_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals(5L, sent.single().params["execution_generation"]?.jsonPrimitive?.longOrNull)
        assertEquals("once", sent.single().params["choice"]?.jsonPrimitive?.contentOrNull)
        assertNull(sent.single().params["all"])
        assertNull(sent.single().params["request_id"])
    }

    @Test
    fun `config set model translates to session mutate with confirmation handshake and deferred flag`() = runTest {
        val proto = canonicalProtocol("req-m1", "req-m2", "req-m3")
        proto.observeEvent(
            eventType = "session.info",
            sid = "s1",
            outerParams = buildJsonObject { put("execution_generation", 2) },
            payload = buildJsonObject { put("revision", 3) },
        )
        val calls = mutableListOf<WireCall>()

        val ask = proto.execute(
            method = GatewayMethods.CONFIG_SET,
            params = mapOf(
                "session_id" to JsonPrimitive("s1"),
                "key" to JsonPrimitive("model"),
                "value" to JsonPrimitive("claude-opus-4-6 --provider anthropic"),
            ),
            currentSessionId = "s1",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject {
                put("session_id", "s1")
                put("operation", "model")
                put("status", "confirmation_required")
                put("confirm", "tok-99")
                put("confirm_message", "Expensive model")
            }
        } as JsonObject

        assertEquals(GatewayMethods.SESSION_MUTATE, calls[0].method)
        assertEquals("model", calls[0].params["operation"]?.jsonPrimitive?.contentOrNull)
        assertEquals(3L, calls[0].params["expected_revision"]?.jsonPrimitive?.longOrNull)
        assertEquals(2L, calls[0].params["expected_generation"]?.jsonPrimitive?.longOrNull)
        val firstPayload = calls[0].params["payload"]!!.jsonObject
        assertEquals("claude-opus-4-6", firstPayload["model"]?.jsonPrimitive?.contentOrNull)
        assertEquals("anthropic", firstPayload["provider"]?.jsonPrimitive?.contentOrNull)
        assertNull(firstPayload["confirm"])
        assertEquals(true, ask["confirm_required"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("Expensive model", ask["confirm_message"]?.jsonPrimitive?.contentOrNull)

        val applied = proto.execute(
            method = GatewayMethods.CONFIG_SET,
            params = mapOf(
                "session_id" to JsonPrimitive("s1"),
                "key" to JsonPrimitive("model"),
                "value" to JsonPrimitive("claude-opus-4-6 --provider anthropic"),
                "confirm_expensive_model" to JsonPrimitive(true),
            ),
            currentSessionId = "s1",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject {
                put("session_id", "s1")
                put("operation", "model")
                put("revision", 4)
                put("execution_generation", 3)
                put("model", "claude-opus-4-6")
                put("provider", "anthropic")
            }
        } as JsonObject

        val secondPayload = calls[1].params["payload"]!!.jsonObject
        assertEquals("tok-99", secondPayload["confirm"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, applied["ok"]?.jsonPrimitive?.booleanOrNull)

        val deferred = proto.execute(
            method = GatewayMethods.CONFIG_SET,
            params = mapOf(
                "session_id" to JsonPrimitive("s1"),
                "key" to JsonPrimitive("model"),
                "value" to JsonPrimitive("claude-opus-4-6 --provider anthropic"),
                "confirm_expensive_model" to JsonPrimitive(true),
            ),
            currentSessionId = "s1",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject {
                put("session_id", "s1")
                put("operation", "model")
                put("status", "deferred")
            }
        } as JsonObject

        assertEquals(4L, calls[2].params["expected_revision"]?.jsonPrimitive?.longOrNull)
        assertEquals(3L, calls[2].params["expected_generation"]?.jsonPrimitive?.longOrNull)
        assertNull(calls[2].params["payload"]!!.jsonObject["confirm"])
        assertEquals(true, deferred["deferred"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test
    fun `config set model with global flag is not downgraded to session mutate`() = runTest {
        val proto = canonicalProtocol()
        val calls = mutableListOf<WireCall>()

        proto.execute(
            method = GatewayMethods.CONFIG_SET,
            params = mapOf(
                "session_id" to JsonPrimitive("s1"),
                "key" to JsonPrimitive("model"),
                "value" to JsonPrimitive("gpt-5 --provider openai --global"),
            ),
            currentSessionId = "s1",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject { put("ok", true) }
        }

        assertEquals(1, calls.size)
        assertEquals(GatewayMethods.CONFIG_SET, calls[0].method)
    }

    @Test
    fun `slash exec model translates to session mutate and formats exec output`() = runTest {
        val proto = canonicalProtocol("req-slash-1")
        proto.observeEvent(
            eventType = "session.info",
            sid = "s1",
            outerParams = buildJsonObject { put("execution_generation", 1) },
            payload = buildJsonObject { put("revision", 2) },
        )
        val calls = mutableListOf<WireCall>()

        val res = proto.execute(
            method = GatewayMethods.SLASH_EXEC,
            params = mapOf(
                "session_id" to JsonPrimitive("s1"),
                "command" to JsonPrimitive("model gpt-5 --provider openrouter"),
            ),
            currentSessionId = "s1",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject {
                put("session_id", "s1")
                put("operation", "model")
                put("revision", 3)
                put("execution_generation", 2)
                put("model", "gpt-5")
                put("provider", "openrouter")
            }
        } as JsonObject

        assertEquals(GatewayMethods.SESSION_MUTATE, calls.single().method)
        assertEquals("model", calls.single().params["operation"]?.jsonPrimitive?.contentOrNull)
        assertEquals("exec", res["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("model: gpt-5 (openrouter)", res["output"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `config set reasoning uses session mutate for session scope and live session with global scope when sessionless`() = runTest {
        val proto = canonicalProtocol("req-r1")
        proto.observeEvent(
            eventType = "session.info",
            sid = "s1",
            outerParams = buildJsonObject { put("execution_generation", 2) },
            payload = buildJsonObject { put("revision", 5) },
        )
        val calls = mutableListOf<WireCall>()

        val sessionRes = proto.execute(
            method = GatewayMethods.CONFIG_SET,
            params = mapOf(
                "session_id" to JsonPrimitive("s1"),
                "key" to JsonPrimitive("reasoning"),
                "value" to JsonPrimitive("high"),
            ),
            currentSessionId = "s1",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject {
                put("session_id", "s1")
                put("operation", "reasoning")
                put("revision", 6)
                put("execution_generation", 3)
                put("effort", "high")
            }
        } as JsonObject

        assertEquals(GatewayMethods.SESSION_MUTATE, calls[0].method)
        assertEquals("reasoning", calls[0].params["operation"]?.jsonPrimitive?.contentOrNull)
        assertEquals("high", calls[0].params["payload"]!!.jsonObject["effort"]?.jsonPrimitive?.contentOrNull)
        assertEquals("high", sessionRes["value"]?.jsonPrimitive?.contentOrNull)

        proto.execute(
            method = GatewayMethods.CONFIG_SET,
            params = mapOf(
                "key" to JsonPrimitive("reasoning"),
                "value" to JsonPrimitive("high"),
            ),
            currentSessionId = "s1",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject { put("key", "reasoning"); put("value", "high"); put("scope", "global") }
        }

        assertEquals(GatewayMethods.CONFIG_SET, calls[1].method)
        assertEquals("s1", calls[1].params["session_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals("global", calls[1].params["scope"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `config get personality projects display personality from full config`() = runTest {
        val proto = canonicalProtocol()
        val calls = mutableListOf<WireCall>()

        val res = proto.execute(
            method = GatewayMethods.CONFIG_GET,
            params = mapOf("key" to JsonPrimitive("personality"), "profile" to JsonPrimitive("coder")),
            currentSessionId = null,
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject {
                putJsonObject("config") {
                    putJsonObject("display") {
                        put("personality", "pirate")
                    }
                }
            }
        } as JsonObject

        assertEquals(GatewayMethods.CONFIG_GET, calls.single().method)
        assertEquals("full", calls.single().params["key"]?.jsonPrimitive?.contentOrNull)
        assertEquals("coder", calls.single().params["profile"]?.jsonPrimitive?.contentOrNull)
        assertEquals("pirate", res["value"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `shell exec and reload env borrow scratch session when no live session exists or candidate is stale`() = runTest {
        val proto = canonicalProtocol("req-c1", "req-c2")
        val calls = mutableListOf<WireCall>()

        val res = proto.execute(
            method = GatewayMethods.SHELL_EXEC,
            params = mapOf("command" to JsonPrimitive("cat ~/.hermes/memories/USER.md")),
            currentSessionId = "dead-sid",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            when (m) {
                GatewayMethods.SHELL_EXEC -> {
                    val sid = p["session_id"]?.jsonPrimitive?.contentOrNull
                    if (sid == "dead-sid") {
                        throw GatewayException(
                            "RPC error 4001: not_found",
                            code = 4001,
                            rpcMessage = "not_found",
                            errorData = buildJsonObject { put("reason", "not_found") },
                        )
                    }
                    buildJsonObject { put("stdout", "hello"); put("stderr", ""); put("code", 0) }
                }
                GatewayMethods.SESSION_CREATE -> buildJsonObject {
                    put("session_id", "scratch-1")
                    put("stored_session_id", "scratch-1")
                    put("subscription_id", "sub-scratch")
                    put("revision", 0)
                    put("execution_generation", 0)
                    put("running", false)
                    put("message_count", 0)
                    put("messages", buildJsonArray {})
                    putJsonObject("info") {}
                }
                GatewayMethods.SESSION_DETACH -> buildJsonObject { put("detached", true) }
                else -> buildJsonObject {}
            }
        } as JsonObject

        assertEquals("hello", res["stdout"]?.jsonPrimitive?.contentOrNull)
        assertEquals(GatewayMethods.SHELL_EXEC, calls[0].method)
        assertEquals("dead-sid", calls[0].params["session_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals(GatewayMethods.SESSION_CREATE, calls[1].method)
        assertEquals(false, calls[1].track)
        assertEquals(true, calls[1].params["hidden"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(GatewayMethods.SHELL_EXEC, calls[2].method)
        assertEquals("scratch-1", calls[2].params["session_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals(GatewayMethods.SESSION_DETACH, calls[3].method)
        assertEquals("sub-scratch", calls[3].params["subscription_id"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `slash branch and compress translate to session mutate and groups retry resolves pending action`() = runTest {
        val proto = canonicalProtocol("req-b1", "req-k1")
        proto.observeEvent(
            eventType = "session.info",
            sid = "s1",
            outerParams = buildJsonObject { put("execution_generation", 1) },
            payload = buildJsonObject { put("revision", 4) },
        )
        val calls = mutableListOf<WireCall>()

        val branchRes = proto.execute(
            method = GatewayMethods.SLASH_EXEC,
            params = mapOf("session_id" to JsonPrimitive("s1"), "command" to JsonPrimitive("/branch Try plan B")),
            currentSessionId = "s1",
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            buildJsonObject {
                put("session_id", "s1")
                put("operation", "branch")
                put("revision", 5)
                put("branched_session_id", "s2")
                put("copied_messages", 6)
            }
        } as JsonObject

        assertEquals("exec", branchRes["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("branch: s2", branchRes["output"]?.jsonPrimitive?.contentOrNull)

        proto.execute(
            method = GatewayMethods.GROUPS_RETRY,
            params = mapOf("room_id" to JsonPrimitive("room-1"), "task_id" to JsonPrimitive("task-9")),
            currentSessionId = null,
        ) { m, p, t ->
            calls += WireCall(m, p, t)
            when (m) {
                GatewayMethods.GROUPS_STATE -> buildJsonObject {
                    putJsonObject("driver_status") {
                        put("pending_actions", buildJsonArray {
                            add(buildJsonObject {
                                put("kind", "retry")
                                put("task_id", "task-9")
                                put("member_id", "m-coder")
                                put("execution_generation", 7)
                            })
                        })
                    }
                }
                else -> buildJsonObject { put("ok", true) }
            }
        }

        val retryCall = calls.last()
        assertEquals(GatewayMethods.GROUPS_RETRY, retryCall.method)
        assertEquals("m-coder", retryCall.params["member_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals(7L, retryCall.params["execution_generation"]?.jsonPrimitive?.longOrNull)
    }
}
