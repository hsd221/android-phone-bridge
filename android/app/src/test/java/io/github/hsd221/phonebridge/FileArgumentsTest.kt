package io.github.hsd221.phonebridge

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FileArgumentsTest {
    private val transfer = "phone_file_transfer"
    private val list = "phone_file_list"
    private fun args() = JSONObject().put("direction", "phone_to_bridge").put("phonePath", "图片/照片.png")
        .put("bridgePath", "copy.jpg").put("maxBytes", 1024L)
    private fun denied(code: String = "INVALID_ARGUMENT", action: () -> Unit) {
        assertEquals(code, assertThrows(ToolFailure::class.java, action).code)
    }

    @Test fun fileGrantsAreIndependentOfLegacyMediaAndOperations() {
        val allLegacy = AccessPolicy(capabilities = Capability.entries.toSet())
        val listing = AccessPolicy(tools = setOf(list))
        for (tool in listOf(list, transfer)) {
            denied("CAPABILITY_DENIED") { allLegacy.requireTool(tool) }
            denied("PAUSED") { listing.copy(pausedAll = true).requireTool(tool) }
        }
        listing.copy(pausedOperations = true).requireTool(list)
        denied("CAPABILITY_DENIED") { listing.requireTool(transfer) }
        val sending = AccessPolicy(tools = setOf(transfer))
        sending.requireTool(transfer)
        denied("OPERATIONS_PAUSED") { sending.copy(pausedOperations = true).requireTool(transfer) }
        denied("CAPABILITY_DENIED") { sending.requireTool(list) }
    }

    @Test fun safePathsAndArgumentsAreRecheckedOnPhone() {
        validateToolArguments(transfer, args())
        validateToolArguments(transfer, args().put("direction", "bridge_to_phone").put("maxBytes", 1L shl 34))
        val listing = JSONObject().put("side", "phone")
        validateToolArguments(list, listing)
        for (path in listOf("", ".", "/absolute", "..", "a//b", "a/../b", "a/.", "bad/", "b\\c", "x:y",
            "nul.txt", "bad\n", "trailing.", ".phone-bridge-temp", "a/".repeat(32) + "b", "a".repeat(256))) {
            denied { validateToolArguments(list, JSONObject().put("side", "phone").put("path", path)) }
            for (key in listOf("phonePath", "bridgePath")) denied { validateToolArguments(transfer, args().put(key, path)) }
        }
        for (bad in listOf(0, -1, 1.2, "5", JSONObject.NULL, 1L shl 54)) {
            denied { validateToolArguments(transfer, args().put("maxBytes", bad)) }
        }
        denied { validateToolArguments(transfer, args().put("overwrite", true)) }
        denied { validateToolArguments(transfer, args().put("direction", "push")) }
        for ((tool, input) in listOf(list to listing, transfer to args())) {
            val steps = JSONArray().put(JSONObject().put("tool", tool).put("args", input))
            denied { ToolBatch.parse(JSONObject().put("steps", steps)) }
        }
    }

    @Test fun thumbnailsRequireAnImageSourceAndExplicitSelection() {
        val image = JSONObject().put("uri", "content://media/external/images/media/24")
        for ((tool, input) in listOf("phone_screenshot" to JSONObject(), "phone_media_read" to image, transfer to args())) {
            denied { validateToolArguments(tool, input.put("thumbnailMaxDimension", 200)) }
            validateToolArguments(tool, input.put("onOversize", "thumbnail").put("maxBytes", MAX_INLINE_BYTES))
            for (bad in listOf(0, 2049, false, "10")) {
                denied { validateToolArguments(tool, input.put("thumbnailMaxDimension", bad)) }
            }
            denied { validateToolArguments(tool, input.put("thumbnailMaxDimension", 20).put("onOversize", "other")) }
        }
        denied { validateToolArguments(transfer, args().put("direction", "bridge_to_phone").put("onOversize", "thumbnail")) }
        denied { validateToolArguments("phone_media_read", image.put("uri", "content://media/external/video/media/24").put("onOversize", "thumbnail")) }
        denied { validateToolArguments("phone_screenshot", JSONObject().put("maxBytes", MAX_INLINE_BYTES + 1)) }
    }
}
