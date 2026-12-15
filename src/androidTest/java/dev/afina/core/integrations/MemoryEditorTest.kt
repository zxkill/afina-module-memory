package dev.afina.core.integrations

import androidx.test.platform.app.InstrumentationRegistry
import dev.afina.core.app.CoreApp
import dev.afina.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

/** Runs the packaged module against the isolated Core E2E database. */
class MemoryEditorTest {
    @Test fun directAccessOwnerVersionAndDelete() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "dev.afina.core.e2e")
        val assets = instrumentation.context.assets
        val dex = assets.open("memory.dex").use { it.readBytes() }
        val manifest = ModuleManifests.parse(assets.open("memory.json").bufferedReader().use { it.readText() })
            .copy(dexSha256 = MessageDigest.getInstance("SHA-256").digest(dex).joinToString("") { "%02x".format(it) })
        val r = CoreApp.runtime
        r.setAccessLocked(false, "test")
        val tools = r.toolRuntime
        val module = ModuleCodeLoader(ModuleHost(context, CoreModuleData(r.store), r.permissions,
            r.oauth, r.events, r.metrics, r.llm, this, tools::isModuleEnabled)).load(manifest, dex)
        tools.register(module)
        val owner = AuthenticatedPrincipal("device", "owner", Role.USER, AuthLevel.STRONG, "user", Long.MAX_VALUE)
        val other = owner.copy(userId = "other")
        for (user in listOf("owner", "other")) {
            r.store.setSetting("catalog_installed:$user:${manifest.id}", "1")
            r.store.ensureUserIntegration(user, manifest.id, manifest.version)
            r.store.updateUserIntegration(user, manifest.id, enabled = true)
        }
        suspend fun call(name: String, args: JsonObject = buildJsonObject {}, who: AuthenticatedPrincipal = owner,
                         direct: Boolean = true, confirmed: Boolean = true) =
            tools.execute(who, "${manifest.id}:memory_$name", args, java.util.UUID.randomUUID().toString(),
                confirmed = confirmed, directClient = direct)
        suspend fun items(who: AuthenticatedPrincipal = owner): JsonArray {
            val result = call("items", who = who)
            assertTrue(result.toString(), result.ok)
            return result.data!!.jsonObject.getValue("items").jsonArray
        }
        try {
            assertFalse(call("items", direct = false).ok)
            assertFalse(tools.available(owner, owner.userId, owner.deviceId).any { it.tool.name == "memory_items" })
            assertTrue(r.integrations.tools(owner, owner.userId, owner.deviceId).any { it.name == "memory_items" })
            for (text in listOf("Моя любимая книга один", "Моя любимая книга два")) {
                val added = call("add", buildJsonObject { put("content", text) })
                assertTrue(added.toString(), added.ok)
            }
            assertEquals(2, items().size)
            assertEquals(0, items(other).size)
            val item = items().first().jsonObject
            val id = item.getValue("id").jsonPrimitive.content
            val version = item.getValue("version").jsonPrimitive.int
            fun args(v: Int, edit: Boolean) = buildJsonObject {
                put("id", id)
                put("version", v)
                if (edit) put("content", "Обновлённая книга")
            }
            assertFalse(call("edit", args(version, true), other).ok)
            assertFalse(call("edit", args(version, true), owner.copy(authLevel = AuthLevel.USER)).ok)
            val edited = call("edit", args(version, true))
            assertTrue(edited.toString(), edited.ok)
            assertEquals("record_changed", call("edit", args(version, true)).errorCode)
            assertEquals("record_changed", call("delete", args(version, false)).errorCode)
            val updated = items().single { it.jsonObject["id"] == item["id"] }.jsonObject
            assertEquals("Обновлённая книга", updated["content"]?.jsonPrimitive?.content)
            val delete = args(version + 1, false)
            assertTrue(call("delete", delete, confirmed = false).needsConfirmation)
            assertFalse(call("delete", delete, other).ok)
            assertTrue(call("delete", delete).ok)
            assertEquals(1, items().size)
            repeat(20) { index ->
                assertTrue(call("add", buildJsonObject { put("content", "Пример номер $index") }).ok)
            }
            val first = call("items").data!!.jsonObject
            assertEquals(20, first["items"]!!.jsonArray.size)
            val offset = first.getValue("nextOffset").jsonPrimitive.int
            val last = call("items", buildJsonObject { put("offset", offset) }).data!!.jsonObject
            val lastId = last["items"]!!.jsonArray.single().jsonObject["id"]
            assertFalse(first["items"]!!.jsonArray.any { it.jsonObject["id"] == lastId })
            assertNull(last["nextOffset"])
            val search = call("items", buildJsonObject { put("query", "КНИГА") }).data!!.jsonObject
            assertEquals(1, search["items"]!!.jsonArray.size)
        } finally {
            tools.unregister(manifest.id)
        }
    }
}
