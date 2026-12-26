package com.minikano.f50_sms.utils

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class KanoCURL(private val context: Context) {
    companion object {
        // 单线程串行发送：限制并发（最多1线程，空闲30秒后回收），排队而非丢弃。
        // 必须跨实例共享——调用方每次转发都会 new 一个 KanoCURL
        private val sender = ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue())
    }

    /** @param args arguments built by [CurlTemplate.build]; they are not split or replaced again here */
    fun send(args: List<String>) {
        sender.execute {
            try {
                // The command and its output contain tokens and SMS content, so log only the status
                KanoLog.w("UFI_TOOLS_LOG_Curl", "正在执行curl命令，共${args.size}个参数")
                val result = ShellKano.executeShellFromAssetsSubfolderWithArgs(
                    context,
                    "shell/curl",
                    *args.toTypedArray(),
                    timeoutMs = 10000
                ) ?: throw Exception("runShellCommand为null")
                val error = Regex("""curl: \([0-9]+\)""").find(result)?.value
                KanoLog.w("UFI_TOOLS_LOG_Curl", "curl命令执行完毕：${error ?: "无错误信息"}")
            } catch (e: Exception) {
                KanoLog.e("UFI_TOOLS_LOG_Curl", "curl请求失败: ${e.message}", e)
            }
        }
    }
}

/**
 * Turns the curl template saved by the user into a list of arguments.
 *
 * Outsiders control the SMS content and the sender, so the template must be split first. Each value
 * is then encoded for its position in the argument (JSON, form, URL or header) and put in.
 * An inserted value therefore cannot become a new argument, an option or an @file reference, and
 * cannot change the structure of the JSON, form or URL.
 */
internal object CurlTemplate {
    private val PLACEHOLDER = Regex("""\{\{([a-z-]+)\}\}""")

    // Short options that take a value (curl 8.0.1)
    private val SHORT_WITH_VALUE = "AbcCdDeEFHKmoPQrtTuUwxXyYz".toCharArray()
    private val DATA = setOf("-d", "--data", "--data-ascii", "--data-binary", "--data-raw", "--json")
    private val DATA_URLENCODE = setOf("--data-urlencode", "--url-query")
    private val FORM = setOf("-F", "--form")
    private val HEADER = setOf("-H", "--header")
    private val LONG_WITH_VALUE = DATA + DATA_URLENCODE + FORM + HEADER + setOf("--form-string", "--url")

    private val JSON_START = Regex("""^\s*(\{\s*["'\}]|\[\s*[\{\["'])""")
    // Text in a JSON string often starts with a square bracket (such as [[Notice]]), so escape
    // one more level only when it is certainly JSON
    private val NESTED_JSON_START = Regex("""^\s*(\{\s*"|\[[\s\[]*("|\{\s*"))""")
    private val JSON_NUMBER = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?""")
    private val FORM_START = Regex("""^[A-Za-z0-9_.\[\]\-\uFDD0-\uFDEF]+=""")
    private val FORM_QUOTED = Regex("""^"((?:[^"\\]|\\.)*)"(.*)$""")
    private val FORM_ATTRIBUTE = Regex(""";\s*(type|filename|headers|encoder)=""")
    // The template must contain the full scheme and host; placeholders may only come after them
    private val URL_WITH_HOST = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*://[^/?#]+|[^/?#:\-][^/?#:]*(:[0-9]+)?)[/?#]""")
    // --next starts another request and can be combined with other short options (-s:)
    private val NEXT = Regex("""--next?|-[A-Za-z#0-9]*:[A-Za-z#0-9:]*""")
    private val CONTROL_CHARS = Regex("""[\x00-\x1F\x7F]+""")

    /** When option is null, value is a standalone argument such as an option without a value or a URL */
    private class Item(val option: String?, val value: String?)

    /**
     * @param valueOf returns the value of a placeholder; null keeps the placeholder as it is
     * @throws IllegalArgumentException if a placeholder is in a position that cannot be made safe
     */
    fun build(template: String, valueOf: (String) -> String?): List<String> {
        // First replace each placeholder with one marker character (a Unicode noncharacter, never in normal text).
        // The real value is written only once, at the end, so placeholders inside a value are not replaced.
        val marks = LinkedHashMap<String, Char>()
        val values = HashMap<Char, String>()
        val marked = PLACEHOLDER.replace(template) { match ->
            val name = match.groupValues[1]
            val mark = marks[name] ?: valueOf(name)?.let { value ->
                ('\uFDD0' + marks.size).also {
                    marks[name] = it
                    values[it] = value.replace("\u0000", "")
                }
            }
            mark?.toString() ?: match.value
        }
        val tokens = splitArgs(marked.trimIndent())
        val items = parse(if (tokens.firstOrNull() == "curl") tokens.drop(1) else tokens)
        // Headers and encoding are decided separately for each request
        val requests = arrayListOf(ArrayList<Item>())
        for (item in items) {
            requests.last().add(item)
            if (item.option == null && item.value.orEmpty().matches(NEXT)) requests.add(ArrayList())
        }
        return requests.flatMap { Renderer(it, values).render() }
    }

    // Keep quoted fragments attached to their argument, e.g. --data='a b' or -H"X: y".
    // This only tokenizes: command substitution and variable expansion are never evaluated.
    private fun splitArgs(command: String): List<String> {
        val result = ArrayList<String>()
        val token = StringBuilder()
        var quote: Char? = null
        var started = false
        var i = 0
        while (i < command.length) {
            val char = command[i]
            when {
                char == '\\' && quote != '\'' -> {
                    require(i + 1 < command.length) { "curl模板末尾的转义符不完整" }
                    val next = command[++i]
                    if (quote == '"' && next !in "\"\\$`\n") token.append('\\')
                    if (next != '\n') token.append(next)
                    started = true
                }
                quote != null -> if (char == quote) quote = null else token.append(char)
                char == '\'' || char == '"' -> {
                    quote = char
                    started = true
                }
                char.isWhitespace() -> {
                    if (started) result.add(token.toString())
                    token.setLength(0)
                    started = false
                }
                else -> { token.append(char); started = true }
            }
            i++
        }
        require(quote == null) { "curl模板的引号未闭合" }
        if (started) result.add(token.toString())
        return result
    }

    private fun parse(tokens: List<String>): List<Item> {
        val items = ArrayList<Item>()
        val rest = tokens.iterator()
        while (rest.hasNext()) {
            val token = rest.next()
            // curl accepts --option=value as well as --option value. Split before rendering
            // so a placeholder in the value cannot be mistaken for a URL.
            val equalsAt = if (token.startsWith("--")) token.indexOf('=') else -1
            if (equalsAt > 2) {
                items.add(Item(token.substring(0, equalsAt), token.substring(equalsAt + 1)))
                continue
            }
            if (token in LONG_WITH_VALUE) {
                items.add(Item(token, if (rest.hasNext()) rest.next() else null))
                continue
            }
            // Short options can be combined (-sd value), and the value can follow the option directly (-dvalue)
            val at = if (token.startsWith("-") && !token.startsWith("--")) {
                token.indexOfAny(SHORT_WITH_VALUE, 1)
            } else -1
            if (at < 0) {
                items.add(Item(null, token))
                continue
            }
            if (at > 1) items.add(Item(null, token.substring(0, at)))
            val attached = token.substring(at + 1)
            val value = attached.ifEmpty { if (rest.hasNext()) rest.next() else null }
            items.add(Item("-" + token[at], value))
        }
        return items
    }

    private class Renderer(private val items: List<Item>, private val values: Map<Char, String>) {
        private val contentType = items
            .firstOrNull { it.option in HEADER && it.value.orEmpty().startsWith("content-type:", true) }
            ?.value?.lowercase()
        private val isForm = contentType?.contains("x-www-form-urlencoded")
            ?: items.any { it.option in DATA && FORM_START.containsMatchIn(it.value.orEmpty()) }
        private val isGet = items.any {
            it.value == "--get" || (it.option == null && it.value.orEmpty().matches(Regex("-[A-Za-z#0-9]*G[A-Za-z#0-9]*")))
        }

        fun render(): List<String> = items.flatMap { item ->
            val value = item.value
            if (value == null || !hasMark(value)) listOfNotNull(item.option, value)
            else when (item.option) {
                null -> listOf(url(value))
                "--url" -> listOf(item.option, url(value))
                "--form-string" -> listOf(item.option, formString(value))
                in DATA -> data(item.option, value)
                in DATA_URLENCODE -> listOf(item.option, dataUrlencode(item.option, value))
                in FORM -> listOf(item.option, form(value))
                in HEADER -> listOf(item.option, header(value))
                else -> reject("选项 ${item.option} 的值里不能使用占位符")
            }
        }

        private fun data(option: String, value: String): List<String> {
            if (option != "--data-raw" && value.startsWith("@")) reject("文件路径里不能使用占位符")
            if (option == "--json" && value[0] in values) reject("--json 的内容必须以 JSON 开头")
            val isJson = JSON_START.containsMatchIn(value)
            val encode: (String, String) -> String = when {
                isJson || option == "--json" || contentType?.contains("json") == true -> ::jsonEncode
                isForm || isGet -> ::urlEncode
                else -> { _, v -> v }
            }
            // --data-raw does not treat a leading @ as a file
            return listOf(if (option == "--json") option else "--data-raw", fill(value, encode))
        }

        // The syntax is content, =content, name=content, @file or name@file; curl encodes the content itself
        private fun dataUrlencode(option: String, value: String): String {
            if (option == "--url-query" && value.startsWith("+")) reject("--url-query 的 + 写法不能使用占位符")
            if ('=' !in value && '@' in value) reject("文件路径里不能使用占位符")
            val full = if ('=' in value) value else "=$value"
            val eq = full.indexOf('=')
            return fill(full) { prefix, v ->
                if (prefix.length <= eq) urlEncode("", v) else embed(prefix.substring(eq + 1), v)
            }
        }

        // Wrap the content in curl's double quotes, so that a leading @ or < and a ;type= in the
        // content lose their special meaning
        private fun form(value: String): String {
            val (name, content) = splitName(value)
            if (content.isNotEmpty() && content[0] in "@<(") reject("文件路径里不能使用占位符")
            val quoted = FORM_QUOTED.find(content)
            val attributesAt = FORM_ATTRIBUTE.find(content)?.range?.first ?: content.length
            val text = quoted?.groupValues?.get(1)?.replace(Regex("""\\(["\\])"""), "$1")
                ?: content.substring(0, attributesAt)
            val attributes = quoted?.groupValues?.get(2) ?: content.substring(attributesAt)
            if (hasMark(attributes)) reject("表单字段的附加属性里不能使用占位符")
            val escaped = fill(text, ::embed).replace("\\", "\\\\").replace("\"", "\\\"")
            return "$name=\"$escaped\"$attributes"
        }

        private fun formString(value: String): String {
            val (name, content) = splitName(value)
            return name + "=" + fill(content, ::embed)
        }

        private fun splitName(value: String): Pair<String, String> {
            val name = value.substringBefore('=', "")
            if (name.isEmpty() || hasMark(name)) reject("表单字段名必须直接写在模板里")
            return name to value.substring(name.length + 1)
        }

        private fun header(value: String): String {
            val name = value.substringBefore(':', "")
            if (name.isEmpty() || name.startsWith("@") || hasMark(name)) reject("请求头名称必须直接写在模板里")
            return fill(value) { prefix, v ->
                embed(prefix.substringAfter(':'), v).replace(CONTROL_CHARS, " ")
            }
        }

        private fun url(value: String): String {
            val beforeMark = value.substring(0, value.indexOfFirst { it in values })
            if (!URL_WITH_HOST.containsMatchIn(beforeMark)) reject("占位符只能写在完整的网址主机名之后")
            return fill(value) { prefix, v ->
                // A lone . or .. would be treated as a path segment
                if ('?' !in prefix && (v == "." || v == "..")) "%20$v" else urlEncode(prefix, v)
            }
        }

        private fun hasMark(text: String) = text.any { it in values }

        /** Scans the template only once; the first parameter of encode is the template text before the placeholder */
        private fun fill(text: String, encode: (String, String) -> String) = buildString {
            text.forEachIndexed { i, c ->
                val value = values[c]
                if (value == null) append(c) else append(encode(text.substring(0, i), value))
            }
        }

        private fun urlEncode(prefix: String, value: String): String {
            val field = prefix.substringAfterLast('&').substringAfter('=', "")
            val decoded = runCatching { URLDecoder.decode(field, "UTF-8") }.getOrDefault(field)
            return URLEncoder.encode(embed(decoded, value), "UTF-8").replace("+", "%20")
        }

        /** If the field content is itself JSON, applies JSON escaping first */
        private fun embed(prefix: String, value: String) =
            if (JSON_START.containsMatchIn(prefix)) jsonEncode(prefix, value) else value

        private fun jsonEncode(prefix: String, value: String): String {
            val open = openJsonString(prefix)
            // If the content of the string is itself JSON, escape for the inner level first
            val inner = open?.let { decodeJsonString(it) }?.takeIf {
                NESTED_JSON_START.containsMatchIn(it) && (openJsonString(it) != null || it.trimEnd().last() in ":,[")
            }
            val quoted = JsonPrimitive(if (inner != null) jsonEncode(inner, value) else value).toString()
            return when {
                open != null || prefix.trimStart().firstOrNull() !in listOf('{', '[') -> quoted.substring(1, quoted.length - 1)
                JSON_NUMBER.matches(value) -> value
                else -> quoted
            }
        }

        private fun decodeJsonString(raw: String): String? =
            runCatching { Json.parseToJsonElement("\"$raw\"").jsonPrimitive.content }.getOrNull()

        /** Returns the content of the string still open at the end of prefix, or null when not inside a string */
        private fun openJsonString(prefix: String): String? {
            var quote: Char? = null
            var start = 0
            var i = 0
            while (i < prefix.length) {
                val c = prefix[i]
                when {
                    quote == null -> if (c == '"' || c == '\'') {
                        quote = c
                        start = i + 1
                    }
                    c == '\\' -> i++
                    c == quote -> quote = null
                }
                i++
            }
            return if (quote != null) prefix.substring(start) else null
        }

        private fun reject(reason: String): Nothing = throw IllegalArgumentException("curl模板无法使用：$reason")
    }
}
