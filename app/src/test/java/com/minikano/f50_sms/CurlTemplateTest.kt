package com.minikano.f50_sms

import com.minikano.f50_sms.utils.CurlTemplate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class CurlTemplateTest {
    // Same as the fillCurl examples in utils.js
    private val telegram =
        """curl -s -X POST https://api.telegram.org/botT/sendMessage -H "Content-Type: application/json" -d '{"chat_id":1,"text":"{{sms-body}} {{sms-time}} {{sms-from}}","parse_mode":"markdown"}'"""
    private val wechat =
        """curl -X POST "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=K" -H "Content-Type: application/json" -d '{"msgtype": "text", "text": {"content": "【号码】{{sms-from}}\n【短信内容】{{sms-body}}\n【时间】{{sms-time}}"}}'"""
    private val pushplus =
        """curl -s -X POST https://www.pushplus.plus/send/  -H "Content-Type: application/x-www-form-urlencoded" -d "token=T&title=有新消息！！&content=**【短信内容】**%0A{{sms-body}}%0A%0A**【时间】**%0A{{sms-time}}%0A%0A**【号码】**%0A{{sms-from}}&template=markdown""""
    private val bark =
        """curl -X "POST" "https://api.day.app/T/" -H 'Content-Type: application/json; charset=utf-8' -d '{"body": "【短信内容】{{sms-body}}\n【时间】{{sms-time}}", "title":"{{sms-from}}", "group": "UFI-TOOLS_SMS", "isArchive":1}'"""

    private val hostile = listOf(
        "it's", "a' b 'c", "a\" b \"c", "\"", "'", "\\", "\\' x \\\" y", "line1\nline2\r\nline3",
        "@/etc/hosts", "<file", "-o x", "--next", "a&b=c%0A+d#e?f", "{{sms-from}} {{sms-body}} {{nickname}}",
        "\",\"x\":\"y", ";type=text/html", "[1-9]{a,b}", "..", "中文 😀",
    )

    private fun build(template: String, body: String = "hello", from: String = "10086") =
        CurlTemplate.build(template) {
            when (it) {
                "sms-body" -> body
                "sms-from" -> from
                "sms-time" -> "2026-01-02 03:04:05"
                "nickname" -> "EXPANDED"
                else -> null
            }
        }

    private fun form(data: String) = data.split("&").associate {
        URLDecoder.decode(it.substringBefore("="), "UTF-8") to URLDecoder.decode(it.substringAfter("="), "UTF-8")
    }

    @Test
    fun documentedTemplatesKeepArgumentsAndDeliverTextUnchanged() {
        for (text in hostile) for ((body, from) in listOf(text to "10086", "hello" to text, text to text)) {
            for (template in listOf(telegram, wechat, pushplus, bark)) {
                val normal = build(template)
                val args = build(template, body, from)
                assertEquals(normal.size, args.size)
                // SMS content affects nothing but the request body
                assertEquals(normal.dropLast(1), args.dropLast(1))
                assertEquals("--data-raw", args[args.size - 2])
            }
            val tg = Json.parseToJsonElement(build(telegram, body, from).last()).jsonObject
            assertEquals(setOf("chat_id", "text", "parse_mode"), tg.keys)
            assertEquals("$body 2026-01-02 03:04:05 $from", tg.getValue("text").jsonPrimitive.content)

            val wx = Json.parseToJsonElement(build(wechat, body, from).last()).jsonObject
            assertEquals(
                "【号码】$from\n【短信内容】$body\n【时间】2026-01-02 03:04:05",
                wx.getValue("text").jsonObject.getValue("content").jsonPrimitive.content
            )

            val bk = Json.parseToJsonElement(build(bark, body, from).last()).jsonObject
            assertEquals(from, bk.getValue("title").jsonPrimitive.content)

            val pp = form(build(pushplus, body, from).last())
            assertEquals(setOf("token", "title", "content", "template"), pp.keys)
            assertEquals(
                "**【短信内容】**\n$body\n\n**【时间】**\n2026-01-02 03:04:05\n\n**【号码】**\n$from",
                pp.getValue("content")
            )
        }
    }

    @Test
    fun leadingAtSignIsNeverAFileReference() {
        val at = "@/etc/hosts"
        assertEquals(listOf("--data-raw", at, "https://ntfy.sh/t"), build("curl -d {{sms-body}} https://ntfy.sh/t", at))
        assertEquals(listOf("-s", "--data-raw", at), build("curl -sd \"{{sms-body}}\"", at))
        assertEquals(listOf("--data-raw", at), build("curl -d{{sms-body}}", at))
        assertEquals(listOf("--data-raw", at), build("curl --data-binary '{{sms-body}}'", at))
        assertEquals(listOf("--data-urlencode", "=$at"), build("curl --data-urlencode '{{sms-body}}'", at))
        assertEquals(listOf("--data-urlencode", "text=$at"), build("curl --data-urlencode 'text={{sms-body}}'", at))
        assertEquals(listOf("-F", "text=\"$at\""), build("curl -F 'text={{sms-body}}'", at))
        assertEquals(
            listOf("-F", "j=\"{\\\"t\\\":\\\"a\\\\\\\"b;type=x\\\"}\";type=application/json"),
            build("""curl -F 'j={"t":"{{sms-body}}"};type=application/json'""", "a\"b;type=x")
        )
    }

    @Test
    fun urlAndHeaderStructureCannotChange() {
        val url = "curl \"https://api.day.app/K/{{sms-from}}/{{sms-body}}?group=sms\""
        assertEquals(listOf("https://api.day.app/K/10086/hello?group=sms"), build(url))
        assertEquals(
            listOf("https://api.day.app/K/%20../a%2F..%3Fx%3D1%26y%23%5B1-9%5D%20%7Bb%7D?group=sms"),
            build(url, "a/..?x=1&y#[1-9] {b}", "..")
        )
        assertEquals(listOf("-H", "Title: a X-Evil: 1"), build("curl -H 'Title: {{sms-from}}'", from = "a\r\nX-Evil: 1"))
    }

    @Test
    fun plainTextBodyIsNotEncoded() {
        assertEquals(
            listOf("-H", "Title: 10086", "--data-raw", "[10086] a&b=1 \"q\"\n中文", "ntfy.sh/topic"),
            build("curl -H \"Title: {{sms-from}}\" -d \"[{{sms-from}}] {{sms-body}}\" ntfy.sh/topic", "a&b=1 \"q\"\n中文")
        )
    }

    @Test
    fun jsonValueOutsideQuotesStaysOneValue() {
        val template = "curl --json '{\"from\":{{sms-from}}}' https://a.example/"
        assertEquals("{\"from\":10086}", build(template)[1])
        assertEquals("{\"from\":\"1,\\\"x\\\":2\"}", build(template, from = "1,\"x\":2")[1])
    }

    @Test
    fun eachRequestAfterNextIsEncodedByItsOwnHeaders() {
        for (next in listOf("--next", "-:", "-s:")) {
            val args = build(
                "curl -H 'Content-Type: application/json' -d '{\"a\":\"{{sms-body}}\"}' https://a.example/ $next " +
                        "-d 'chat=1&text={{sms-body}}' https://b.example/",
                "x&chat=999"
            )
            assertEquals("{\"a\":\"x&chat=999\"}", args[3])
            assertEquals("chat=1&text=x%26chat%3D999", args[args.size - 2])
        }
    }

    @Test
    fun jsonInsideJsonStringKeepsItsStructure() {
        val template = """curl -H 'Content-Type: application/json' -d '{"type":"text","content":"{\"text\":\"[{{sms-from}}] {{sms-body}}\"}"}' https://a.example/"""
        for (text in hostile + "hi\",\"at\":\"all") {
            val outer = Json.parseToJsonElement(build(template, text)[3]).jsonObject
            assertEquals(setOf("type", "content"), outer.keys)
            val inner = Json.parseToJsonElement(outer.getValue("content").jsonPrimitive.content).jsonObject
            assertEquals(setOf("text"), inner.keys)
            assertEquals("[10086] $text", inner.getValue("text").jsonPrimitive.content)
        }
        val rows = """curl --json '{"c":"[[{\"text\":\"{{sms-body}}\"}]]"}' https://a.example/"""
        assertEquals("""{"c":"[[{\"text\":\"hi\\\",\\\"at\\\":\\\"all\"}]]"}""", build(rows, "hi\",\"at\":\"all")[1])
        // Plain text that starts with a square bracket is not JSON and stays unchanged
        for (title in listOf("[[SMS]]", "[\\\"SMS\\\"]")) {
            val plain = """curl --json '{"text":"$title {{sms-body}}"}' https://a.example/"""
            assertEquals("{\"text\":\"$title hello\"}", build(plain)[1])
        }
    }

    @Test
    fun unsafePositionsAreRejected() {
        for (template in listOf(
            "curl -d @/sdcard/{{sms-from}} https://a.example/",
            "curl --data-urlencode text@{{sms-from}} https://a.example/",
            "curl -F 'f=@/sdcard/{{sms-from}}' https://a.example/",
            "curl -F 'f=a;filename={{sms-from}}' https://a.example/",
            "curl -H '{{sms-from}}' https://a.example/",
            "curl -o {{sms-from}} https://a.example/",
            "curl --output {{sms-from}} https://a.example/",
            "curl {{sms-body}}",
            "curl https://{{sms-from}}/x",
            "curl https:/{{sms-from}}",
            "curl https://a.example{{sms-from}}/x",
            "curl -{{sms-from}} https://a.example/",
        )) {
            val error = assertThrows(template, IllegalArgumentException::class.java) { build(template) }
            assertTrue(error.message!!.startsWith("curl模板无法使用"))
        }
    }

    @Test
    fun templateWithoutPlaceholdersIsUntouched() {
        assertEquals(
            listOf("-X", "POST", "-d", "@/sdcard/a.txt", "-o", "/dev/null", "https://a.example/{{unknown}}"),
            build("curl -XPOST -d @/sdcard/a.txt -o /dev/null https://a.example/{{unknown}}")
        )
    }
}
