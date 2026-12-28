package com.example

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import android.content.ClipboardManager
import android.content.ClipData
import androidx.compose.ui.platform.LocalContext
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

@Composable
fun CalculatorAccessGate(
    onUnlock: () -> Unit,
    onSecretCode: (String) -> Unit
) {
    var expression by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<String?>(null) }
    var hasError by remember { mutableStateOf(false) }
    var inverse by remember { mutableStateOf(false) }
    var degrees by remember { mutableStateOf(true) }
    var memory by remember { mutableStateOf(0.0) }
    var answer by remember { mutableStateOf(0.0) }
    val context = LocalContext.current
    var history by remember(context) { mutableStateOf(loadCalculatorHistory(context)) }
    var showHistory by remember { mutableStateOf(false) }

    val portraitKeys = listOf(
        listOf("AC", "DEL", "%", "÷"),
        listOf("7", "8", "9", "×"),
        listOf("4", "5", "6", "−"),
        listOf("1", "2", "3", "+"),
        listOf("00", "0", ".", "=")
    )
    val scientificKeys = listOf(
        listOf("2nd", "DEG", "sin", "cos", "tan", "ln", "log", "√", "∛"),
        listOf("x²", "xʸ", "1/x", "(", ")", "π", "e", "!", "DEL"),
        listOf("MC", "MR", "M+", "M-", "MS", "%", "±", "ANS", "AC"),
        listOf("7", "8", "9", "÷", "4", "5", "6", "×", "00"),
        listOf("1", "2", "3", "−", "0", ".", "+", "=", "10ˣ")
    )

    fun currentValue(): Double = CalculatorMath.evaluate(expression, degrees, answer)

    fun press(key: String) {
        fun append(value: String) {
            if (expression.length + value.length <= 96) {
                expression += value
                result = null
                hasError = false
            }
        }
        fun clear() {
            expression = ""
            result = null
            hasError = false
        }
        when (key) {
            "AC", "MC" -> {
                if (key == "MC") memory = 0.0 else clear()
            }
            "DEL" -> { expression = expression.dropLast(1); result = null; hasError = false }
            "2nd" -> inverse = !inverse
            "DEG" -> degrees = !degrees
            "π" -> append("pi")
            "e" -> append("e")
            "ANS" -> append(CalculatorMath.format(answer))
            "x²" -> append("^2")
            "xʸ" -> append("^")
            "1/x" -> append("1/(")
            "10ˣ" -> append("10^(")
            "√" -> append("sqrt(")
            "∛" -> append("cbrt(")
            "sin", "cos", "tan" -> {
                val function = if (inverse) "a$key" else key
                append("$function(")
                inverse = false
            }
            "ln", "log" -> append("$key(")
            "!" -> append("!")
            "%" -> append("%")
            "±" -> {
                if (expression.isNotBlank()) {
                    expression = if (expression.startsWith("-(") && expression.endsWith(")")) {
                        expression.substring(2, expression.length - 1)
                    } else {
                        "-($expression)"
                    }
                    result = null
                    hasError = false
                } else {
                    append("-")
                }
            }
            "M+" -> runCatching { memory += currentValue() }.onSuccess { result = "M = ${CalculatorMath.format(memory)}" }
            "M-" -> runCatching { memory -= currentValue() }.onSuccess { result = "M = ${CalculatorMath.format(memory)}" }
            "MS" -> runCatching { memory = currentValue() }.onSuccess { result = "M = ${CalculatorMath.format(memory)}" }
            "MR" -> append(CalculatorMath.format(memory))
            "=" -> {
                val value = expression.trim()
                when {
                    isValidAccessPin(value) -> { clear(); onUnlock() }
                    value in SecretCodeRegistry.codes -> { clear(); onSecretCode(value) }
                    value.isBlank() -> Unit
                    else -> try {
                        val originalExpression = value
                        val calculated = currentValue()
                        answer = calculated
                        val formattedResult = CalculatorMath.format(calculated)
                        result = formattedResult
                        expression = formattedResult
                        hasError = false
                        val entry = CalculatorHistoryEntry(originalExpression, formattedResult, System.currentTimeMillis(), degrees)
                        history = (listOf(entry) + history).take(CALCULATOR_HISTORY_LIMIT)
                        saveCalculatorHistory(context, history)
                    } catch (_: Exception) {
                        result = "Error"
                        hasError = true
                    }
                }
            }
            else -> {
                val token = when (key) { "×" -> "*"; "÷" -> "/"; "−" -> "-"; else -> key }
                append(token)
            }
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            val landscape = maxWidth > maxHeight
            if (landscape) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CalculatorDisplay(
                        expression, result, hasError,
                        Modifier.weight(0.78f).fillMaxHeight(),
                        title = "Calculator",
                        mode = if (degrees) "DEG" else "RAD",
                        memoryActive = memory != 0.0,
                        historyCount = history.size,
                        onHistoryClick = { showHistory = true }
                    )
                    CalculatorKeypad(
                        scientificKeys, ::press, Modifier.weight(2.22f),
                        compact = true,
                        inverse = inverse
                    )
                }
            } else {
                Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CalculatorDisplay(expression, result, hasError, Modifier.weight(0.9f).fillMaxWidth(), historyCount = history.size, onHistoryClick = { showHistory = true })
                    CalculatorKeypad(portraitKeys, ::press, Modifier.weight(1.5f))
                }
            }
        }
    }

    if (showHistory) {
        CalculatorHistoryDialog(
            entries = history,
            context = context,
            onDismiss = { showHistory = false },
            onClear = { history = emptyList(); saveCalculatorHistory(context, history) },
            onUse = { entry ->
                expression = entry.expression
                result = null
                answer = entry.result.toDoubleOrNull() ?: answer
                degrees = entry.degrees
                hasError = false
                showHistory = false
            }
        )
    }
}

@Composable
private fun CalculatorDisplay(
    expression: String,
    result: String?,
    error: Boolean,
    modifier: Modifier = Modifier,
    title: String = "NSiO CALCULATOR",
    mode: String? = null,
    memoryActive: Boolean = false,
    historyCount: Int = 0,
    onHistoryClick: (() -> Unit)? = null
) {
    Column(
        modifier = modifier.padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Bottom,
        horizontalAlignment = Alignment.End
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (mode != null) Text(mode + if (memoryActive) "  •  M" else "", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                if (onHistoryClick != null) Text("Riwayat ($historyCount)", modifier = Modifier.clickable(onClick = onHistoryClick), color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = expression.ifBlank { "0" }.replace("*", "×").replace("/", "÷").replace("-", "−"),
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = if (mode == null) 36.sp else 30.sp,
            fontWeight = FontWeight.Light,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End
        )
        if (result != null) {
            Text(
                result,
                color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 16.sp,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        // PIN instructions are intentionally omitted: the keypad is the only access UI.
    }
}

@Composable
private fun CalculatorKeypad(
    keys: List<List<String>>,
    onPress: (String) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    inverse: Boolean = false
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp)) {
        keys.forEach { row ->
            Row(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp)
            ) {
                row.forEach { key ->
                    val special = key in setOf(
                        "AC", "DEL", "%", "÷", "×", "−", "+", "2nd", "DEG",
                        "MC", "MR", "M+", "M-", "MS", "±", "ANS"
                    )
                    val equals = key == "="
                    Surface(
                        modifier = Modifier.weight(1f).fillMaxHeight().clickable { onPress(key) }.focusable(),
                        shape = RoundedCornerShape(if (compact) 10.dp else 18.dp),
                        color = when {
                            equals -> MaterialTheme.colorScheme.primaryContainer
                            key == "2nd" && inverse -> MaterialTheme.colorScheme.secondaryContainer
                            special -> MaterialTheme.colorScheme.surfaceVariant
                            compact && key in setOf("sin", "cos", "tan", "ln", "log", "√", "∛", "π", "e", "!", "x²", "xʸ") -> MaterialTheme.colorScheme.secondaryContainer
                            else -> MaterialTheme.colorScheme.surface
                        },
                        tonalElevation = 0.dp,
                        shadowElevation = 1.dp
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                key,
                                color = if (equals) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                fontSize = when {
                                    compact -> if (key.length > 3) 10.sp else 13.sp
                                    key.length > 2 -> 16.sp
                                    else -> 22.sp
                                },
                                fontWeight = if (equals) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val CALCULATOR_HISTORY_PREFS = "nsio_calculator_history"
private const val CALCULATOR_HISTORY_KEY = "entries"
private const val CALCULATOR_HISTORY_LIMIT = 100

private data class CalculatorHistoryEntry(val expression: String, val result: String, val timestamp: Long, val degrees: Boolean)

private fun loadCalculatorHistory(context: Context): List<CalculatorHistoryEntry> {
    val raw = context.getSharedPreferences(CALCULATOR_HISTORY_PREFS, Context.MODE_PRIVATE).getString(CALCULATOR_HISTORY_KEY, null) ?: return emptyList()
    return runCatching {
        val json = JSONArray(raw)
        (0 until json.length()).mapNotNull { index ->
            val item = json.optJSONObject(index) ?: return@mapNotNull null
            val expression = item.optString("expression")
            val result = item.optString("result")
            if (expression.isBlank() || result.isBlank()) null else CalculatorHistoryEntry(expression, result, item.optLong("timestamp"), item.optBoolean("degrees", true))
        }.take(CALCULATOR_HISTORY_LIMIT)
    }.getOrDefault(emptyList())
}

private fun saveCalculatorHistory(context: Context, entries: List<CalculatorHistoryEntry>) {
    val json = JSONArray()
    entries.take(CALCULATOR_HISTORY_LIMIT).forEach { entry ->
        json.put(JSONObject().apply { put("expression", entry.expression); put("result", entry.result); put("timestamp", entry.timestamp); put("degrees", entry.degrees) })
    }
    context.getSharedPreferences(CALCULATOR_HISTORY_PREFS, Context.MODE_PRIVATE).edit().putString(CALCULATOR_HISTORY_KEY, json.toString()).apply()
}

@Composable
private fun CalculatorHistoryDialog(
    entries: List<CalculatorHistoryEntry>,
    context: Context,
    onDismiss: () -> Unit,
    onClear: () -> Unit,
    onUse: (CalculatorHistoryEntry) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    val filteredEntries = remember(entries, searchQuery) {
        val query = searchQuery.trim()
        if (query.isEmpty()) entries else entries.filter {
            it.expression.contains(query, ignoreCase = true) ||
                it.result.contains(query, ignoreCase = true)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        title = { Text("Riwayat Perhitungan") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (entries.isNotEmpty()) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Cari ekspresi atau hasil") }
                    )
                }
                when {
                    entries.isEmpty() -> Text(
                        "Belum ada perhitungan tersimpan.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    filteredEntries.isEmpty() -> Text(
                        "Tidak ada riwayat yang cocok.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    else -> filteredEntries.forEach { entry ->
                        Column(
                            Modifier.fillMaxWidth().clickable { onUse(entry) }.padding(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                entry.expression.replace("*", "×").replace("/", "÷").replace("-", "−"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 14.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "= " + entry.result,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(entry.timestamp)),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("Ekspresi kalkulator", entry.expression))
                                }) { Text("Salin ekspresi") }
                                TextButton(onClick = {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("Hasil kalkulator", entry.result))
                                }) { Text("Salin hasil") }
                            }
                            Text(
                                "Pilih untuk mengedit dan menghitung ulang",
                                color = MaterialTheme.colorScheme.primary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (entries.isNotEmpty()) TextButton(onClick = onClear) { Text("Hapus riwayat") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Tutup") } }
    )
}
object SecretCodeRegistry {
    data class Entry(val code: String, val title: String, val description: String)
    val entries = listOf(
        Entry("000", "Daftar kode rahasia", "Menampilkan daftar kode yang tersedia"),
        Entry("101", "Developer diagnostics", "Menampilkan panel diagnostik aplikasi dan status komponen nyata"),
        Entry("102", "Pembaruan aplikasi", "Memeriksa update NSiO dan membuka popup untuk mengunduh versi terbaru"),
        Entry("103", "Panduan gestur", "Menampilkan panduan gestur dan navigasi"),
        Entry("104", "Mode tampilan", "Mengganti mode tampilan NSiO"),
        Entry("111", "Riwayat crash dan ANR", "Membuka riwayat seluruh log crash dan ANR yang tersimpan"),
        Entry("123", "Bersihkan cache", "Menghapus file sementara dengan konfirmasi"),
        Entry("200", "Info aplikasi", "Membuka detail aplikasi di Pengaturan Android"),
        Entry("202", "Pengaturan notifikasi", "Membuka pengaturan notifikasi NSiO"),
        Entry("333", "Informasi sistem", "Menampilkan informasi perangkat dan Android"),
        Entry("444", "Diagnostik media player", "Menampilkan status engine, playback, buffering, durasi, posisi, dan error"),
        Entry("445", "Riwayat Diagnostik Telegram", "Membuka riwayat otomatis proses pemulihan, pembacaan TDLib, dan kegagalan pemutaran Telegram"),
        Entry("456", "Refresh sumber", "Memulai penyegaran sumber playlist"),
        Entry("555", "Informasi jaringan", "Menampilkan status konektivitas"),
        Entry("666", "Informasi izin", "Memeriksa status izin yang dideklarasikan aplikasi"),
        Entry("777", "Penyimpanan", "Menghitung ukuran direktori data NSiO dan kapasitas partisi secara terpisah"),
        Entry("888", "Statistik aplikasi", "Menampilkan jumlah media dan playlist")
    )
    val codes: Set<String> = entries.map { it.code }.toSet()
    val allCodes: String = entries.joinToString("\n") { "${it.code} =  ${it.title}\n${it.description}" }
}

private fun isValidAccessPin(value: String): Boolean {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    return digest == "03122084549941efe9eb5c75f4dcdeb82654e086fb54da8fa4e92d06680f4e57"
}

internal object CalculatorMath {
    fun evaluate(expression: String, degrees: Boolean = true, answer: Double = 0.0): Double {
        val parser = Parser(expression, degrees, answer)
        val value = parser.expression()
        parser.skipSpaces()
        require(parser.atEnd()) { "Unexpected token" }
        require(value.isFinite()) { "Invalid result" }
        return value
    }

    fun format(value: Double): String {
        require(value.isFinite())
        return if (value % 1.0 == 0.0 && value >= Long.MIN_VALUE.toDouble() && value <= Long.MAX_VALUE.toDouble()) {
            value.toLong().toString()
        } else {
            value.toString()
        }
    }

    private class Parser(
        private val source: String,
        private val degrees: Boolean,
        private val answer: Double
    ) {
        private var index = 0
        fun atEnd() = index >= source.length
        fun skipSpaces() { while (!atEnd() && source[index].isWhitespace()) index++ }

        fun expression(): Double {
            var value = term()
            while (true) {
                skipSpaces()
                when {
                    consume('+') -> value += term()
                    consume('-') -> value -= term()
                    else -> return value
                }
            }
        }

        private fun term(): Double {
            var value = unary()
            while (true) {
                skipSpaces()
                when {
                    consume('*') -> value *= unary()
                    consume('/') -> { val divisor = unary(); require(divisor != 0.0); value /= divisor }
                    consume('%') -> { value /= 100.0 }
                    else -> return value
                }
            }
        }

        // Exponentiation binds more tightly than a leading sign and remains right-associative:
        // -2^2 == -(2^2), while 2^-2 and 2^3^2 are also parsed correctly.
        private fun power(): Double {
            val base = postfix()
            skipSpaces()
            return if (consume('^')) base.pow(unary()) else base
        }

        private fun unary(): Double {
            skipSpaces()
            if (consume('+')) return unary()
            if (consume('-')) return -unary()
            return power()
        }

        private fun postfix(): Double {
            var value = primary()
            while (true) {
                skipSpaces()
                if (consume('!')) value = factorial(value) else return value
            }
        }

        private fun primary(): Double {
            skipSpaces()
            if (consume('(')) {
                val value = expression()
                skipSpaces()
                require(consume(')'))
                return value
            }
            if (!atEnd() && (source[index].isDigit() || source[index] == '.')) return number()
            val identifier = identifier()
            return when (identifier) {
                "pi" -> PI
                "e" -> kotlin.math.E
                "ans" -> answer
                "sqrt" -> sqrt(argument())
                "cbrt" -> Math.cbrt(argument())
                "abs" -> abs(argument())
                "exp" -> exp(argument())
                "ln" -> ln(positiveArgument())
                "log" -> log10(positiveArgument())
                "log2" -> kotlin.math.log2(positiveArgument())
                "sin" -> sin(toRadians(argument()))
                "cos" -> cos(toRadians(argument()))
                "tan" -> tan(toRadians(argument()))
                "asin" -> fromRadians(asin(argument().also { require(it in -1.0..1.0) }))
                "acos" -> fromRadians(acos(argument().also { require(it in -1.0..1.0) }))
                "atan" -> fromRadians(atan(argument()))
                else -> throw IllegalArgumentException("Unknown function")
            }
        }

        private fun argument(): Double {
            skipSpaces()
            require(consume('('))
            val value = expression()
            skipSpaces()
            require(consume(')'))
            require(value.isFinite())
            return value
        }

        private fun positiveArgument(): Double = argument().also { require(it > 0.0) }
        private fun toRadians(value: Double) = if (degrees) Math.toRadians(value) else value
        private fun fromRadians(value: Double) = if (degrees) Math.toDegrees(value) else value

        private fun number(): Double {
            val start = index
            var decimal = false
            while (!atEnd()) {
                val char = source[index]
                if (char.isDigit()) index++
                else if (char == '.' && !decimal) { decimal = true; index++ }
                else break
            }
            if (!atEnd() && (source[index] == 'E' || source[index] == 'e') && index > start) {
                val exponentStart = index++
                if (!atEnd() && (source[index] == '+' || source[index] == '-')) index++
                val digitsStart = index
                while (!atEnd() && source[index].isDigit()) index++
                if (digitsStart == index) index = exponentStart
            }
            return source.substring(start, index).toDouble()
        }

        private fun identifier(): String {
            val start = index
            while (!atEnd() && source[index].isLetter()) index++
            require(index > start) { "Expected number or function" }
            return source.substring(start, index).lowercase()
        }

        private fun factorial(value: Double): Double {
            require(value >= 0.0 && value <= 170.0 && value % 1.0 == 0.0)
            var result = 1.0
            for (number in 2..value.toInt()) result *= number
            return result
        }

        private fun consume(char: Char): Boolean {
            if (!atEnd() && source[index] == char) { index++; return true }
            return false
        }
    }
}
