package cn.tingmo.desktop

import java.io.File
import java.io.PrintWriter
import org.json.JSONObject

/** One request per line on private pipes. Never print book contents or paths to diagnostic logs. */
object StudioBridge {
    @JvmStatic
    fun main(args: Array<String>) {
        val data = File(args.single())
        val input = System.`in`.bufferedReader(Charsets.UTF_8)
        val output = PrintWriter(System.out, true, Charsets.UTF_8)
        DesktopApi(data).use { api ->
            input.forEachLine { line ->
                val response = JSONObject()
                try {
                    val request = JSONObject(line)
                    response.put("id", request.getLong("id"))
                    val result =
                        api.call(request.getString("method"), request.getJSONObject("params"))
                    response.put("result", result)
                } catch (error: IllegalArgumentException) {
                    response.put("error", error.message ?: "参数无效")
                } catch (_: Exception) {
                    response.put("error", "书库操作失败，请检查文件和目录权限")
                }
                output.println(response)
            }
        }
    }
}
