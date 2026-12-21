package io.github.hsd221.phonebridge

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.DocumentsContract
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class FileTransferTest {
    @get:Rule val appUpdates = AppUpdateFixture()
    private val session = DataMcpSession()
    private val prefs = session.prefs
    private val folder = "Bridge-" + UUID.randomUUID().toString().take(8)
    private val folderId = "primary:Documents/$folder"
    private val tree = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", folderId)
    private val resolver = session.context.contentResolver
    private val list = "phone_file_list"
    private val transfer = "phone_file_transfer"

    // 仅定位测试目录，仍通过系统文件选择器、确认框和产品的授权回调获取持久授权。
    private fun grantFolder() {
        val instrumentation = session.instrumentation
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action == Intent.ACTION_OPEN_DOCUMENT_TREE) {
                    intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(tree.authority!!, folderId))
                }
                return null
            }
        }
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        instrumentation.addMonitor(monitor)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity {
                    it.findViewById<View>(R.id.nav_access).performClick()
                    it.findViewById<View>(R.id.select_transfer_tree).performClick()
                }
                var pickerWindow = -1
                session.eventually("System folder picker did not open the synthetic folder") {
                    val root = automation.rootInActiveWindow ?: return@eventually false
                    if (root.packageName != "com.android.documentsui" || root.findAccessibilityNodeInfosByText(folder).isEmpty()) return@eventually false
                    pickerWindow = root.windowId
                    clickPositive(root)
                }
                session.eventually("System folder grant confirmation unavailable") {
                    val root = automation.rootInActiveWindow ?: return@eventually false
                    root.packageName == "com.android.documentsui" && root.windowId != pickerWindow && clickPositive(root)
                }
                session.eventually("App did not save the selected folder") { prefs.transferTree == tree }
                assertTrue(resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission })
            }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    private fun clickPositive(root: AccessibilityNodeInfo) = root.findAccessibilityNodeInfosByViewId("android:id/button1")
        .any { it.isVisibleToUser && it.isEnabled && it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }

    private fun args(direction: String, phone: String, bridge: String) = JSONObject()
        .put("direction", direction).put("phonePath", phone).put("bridgePath", bridge)

    private fun entries(side: String, path: String? = null): List<JSONObject> {
        val data = session.ok(list, JSONObject().put("side", side).put("path", path)).getJSONArray("entries")
        return (0 until data.length()).map(data::getJSONObject)
    }

    private fun checkThumbnail() {
        val random = Random(42)
        val pixels = IntArray(320 * 180) { random.nextInt() or 0xff000000.toInt() }
        val source = Bitmap.createBitmap(pixels, 320, 180, Bitmap.Config.ARGB_8888)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, folderId)
        val image = requireNotNull(DocumentsContract.createDocument(resolver, parent, "image/png", "noise.png"))
        try {
            resolver.openOutputStream(image)!!.use { assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { source.recycle() }
        val request = args("phone_to_bridge", "noise.png", "preview.jpg").put("maxBytes", 16384)
        session.denied("FILE_TOO_LARGE", transfer, request)
        val result = session.ok(transfer, request.put("onOversize", "thumbnail").put("thumbnailMaxDimension", 96))
        assertTrue(result.getBoolean("thumbnail"))
        assertTrue(result.getLong("sizeBytes") in 1L..16384L)
        val copy = session.ok(transfer, args("bridge_to_phone", "preview.jpg", "preview.jpg"))
        assertEquals(result.getString("sha256"), copy.getString("sha256"))
        val preview = DocumentsContract.buildDocumentUriUsingTree(tree, "$folderId/preview.jpg")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(preview)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        assertEquals("image/jpeg", bounds.outMimeType)
        assertEquals(result.getInt("width"), bounds.outWidth)
        assertEquals(result.getInt("height"), bounds.outHeight)
        assertTrue(bounds.outWidth in 1..96 && bounds.outHeight in 1..bounds.outWidth)
    }

    @Test fun systemFolderAndMcpRoundTrip(): Unit = runBlocking {
        assumeTrue(session.arguments.getString("dataToolTest") == "true")
        session.start()
        try {
            val push = args("bridge_to_phone", "incoming/phone.bin", "fixture.bin")
            val pull = args("phone_to_bridge", "incoming/phone.bin", "returned.bin")
            session.denied("CAPABILITY_DENIED", list, JSONObject().put("side", "bridge"))
            session.denied("CAPABILITY_DENIED", transfer, push)
            prefs.setPermissions(tools = setOf(list, transfer))
            session.denied("FILE_FOLDER_REQUIRED", list, JSONObject().put("side", "phone"))
            session.denied("FILE_FOLDER_REQUIRED", transfer, push)
            assertEquals("", session.shell("mkdir -p /sdcard/Documents && mkdir /sdcard/Documents/$folder && mkdir /sdcard/Documents/$folder/incoming"))
            grantFolder()
            prefs.setPermissions(tools = setOf(list))
            val fixture = entries("bridge").single()
            assertEquals("fixture.bin", fixture.getString("name"))
            val size = fixture.getLong("sizeBytes")
            assertTrue(size > 1024 * 1024)
            assertEquals("directory", entries("phone").single().getString("type"))
            session.denied("CAPABILITY_DENIED", transfer, push)
            prefs.setPermissions(tools = setOf(list, transfer))
            prefs.setFlag("pausedOperations", true)
            session.denied("OPERATIONS_PAUSED", transfer, push)
            assertTrue(entries("phone", "incoming").isEmpty())
            prefs.setFlag("pausedOperations", false)
            val sent = session.ok(transfer, push.put("maxBytes", size))
            assertFalse(sent.getBoolean("thumbnail"))
            assertEquals(size, sent.getLong("sizeBytes"))
            session.denied("FILE_EXISTS", transfer, push)
            val phoneFile = entries("phone", "incoming").single()
            assertEquals("phone.bin", phoneFile.getString("name"))
            assertEquals(size, phoneFile.getLong("sizeBytes"))
            session.denied("FILE_TOO_LARGE", transfer, pull.put("maxBytes", size - 1))
            val received = session.ok(transfer, pull.put("maxBytes", size))
            assertEquals(size, received.getLong("sizeBytes"))
            assertEquals(sent.getString("sha256"), received.getString("sha256"))
            session.denied("FILE_EXISTS", transfer, pull)
            checkThumbnail()
            prefs.setFlag("pausedAll", true)
            session.denied("PAUSED", list, JSONObject().put("side", "phone"))
            session.note("PASS: system tree grant, scoped listings, default denial and pauses, file round trip, conflicts, size limits and phone-generated JPEG.")
        } finally {
            try {
                if (prefs.transferTree == tree) {
                    assertTrue(DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, folderId)))
                    prefs.transferTree = null
                }
            } finally { session.close() }
        }
    }
}
