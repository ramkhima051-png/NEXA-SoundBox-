package com.nexa.soundbox.ui

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.nexa.soundbox.core.PaymentEvent
import java.text.SimpleDateFormat
import java.util.*

private val BgDark = Color(0xFF070B14)
private val CardDark = Color(0xFF101829)
private val CardStroke = Color(0xFF22304D)
private val NeonGreen = Color(0xFF00E676)
private val NeonGold = Color(0xFFFFC107)
private val DangerRed = Color(0xFFEF4444)
private val TextMuted = Color(0xFF94A3B8)

private val DecimalRegex = Regex("^\\d{0,7}(\\.\\d{0,2})?$")

data class VoiceSettings(
    val language: String = "हिंदी",
    val speed: Float = 1.0f,
    val pitch: Float = 1.0f,
    val quietHoursEnabled: Boolean = false
)

@Composable
fun NexaSoundBoxApp(
    payments: List<PaymentEvent>,
    blockedCount: Int,
    isListenerActive: Boolean,
    isBatteryUnrestricted: Boolean,
    isAlertActive: Boolean = false,
    merchantUpiId: String = "",
    merchantName: String = "NEXA STORE",
    voiceSettings: VoiceSettings = VoiceSettings(),
    onMerchantChange: (upiId: String, name: String) -> Unit = { _, _ -> },
    onVoiceSettingsChange: (VoiceSettings) -> Unit = {},
    onOpenListenerSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onTestVoice: (String, VoiceSettings) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var currentVoice by remember(voiceSettings) { mutableStateOf(voiceSettings) }
    var currentUpi by remember(merchantUpiId) { mutableStateOf(merchantUpiId) }
    var currentName by remember(merchantName) { mutableStateOf(merchantName) }

    Scaffold(
        containerColor = BgDark,
        bottomBar = {
            NavigationBar(containerColor = CardDark, tonalElevation = 0.dp) {
                val items = listOf(
                    Triple("Home", Icons.Default.Home, 0),
                    Triple("QR & POS", Icons.Default.QrCode2, 1),
                    Triple("History", Icons.Default.ReceiptLong, 2),
                    Triple("Settings", Icons.Default.Tune, 3)
                )
                items.forEach { (label, icon, idx) ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label, fontSize = 11.sp, fontWeight = FontWeight.Bold) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = BgDark,
                            selectedTextColor = NeonGreen,
                            indicatorColor = NeonGreen,
                            unselectedIconColor = TextMuted,
                            unselectedTextColor = TextMuted
                        )
                    )
                }
            }
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            when (selectedTab) {
                0 -> HomeDashboardTab(
                    payments = payments,
                    blockedCount = blockedCount,
                    isListenerActive = isListenerActive,
                    isBatteryUnrestricted = isBatteryUnrestricted,
                    isAlertActive = isAlertActive,
                    onOpenListenerSettings = onOpenListenerSettings,
                    onOpenBatterySettings = onOpenBatterySettings,
                    onTestVoice = {
                        onTestVoice("NEXA SoundBox पर 500 रुपये प्राप्त हुए", currentVoice)
                    }
                )
                1 -> FixedPaymentQrTab(
                    upiId = currentUpi,
                    merchantName = currentName,
                    onSaveMerchant = { upi, name ->
                        currentUpi = upi
                        currentName = name
                        onMerchantChange(upi, name)
                    },
                    onTestVoice = { msg -> onTestVoice(msg, currentVoice) }
                )
                2 -> HistoryTab(payments = payments)
                3 -> SettingsTab(
                    settings = currentVoice,
                    onChange = {
                        currentVoice = it
                        onVoiceSettingsChange(it)
                    },
                    onTestVoice = {
                        onTestVoice("नमस्ते, यह NEXA SoundBox का टेस्ट अलर्ट है", currentVoice)
                    }
                )
            }
        }
    }
}

private fun isToday(timestamp: Long): Boolean {
    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply { timeInMillis = timestamp }
    return now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
}

@Composable
private fun HomeDashboardTab(
    payments: List<PaymentEvent>,
    blockedCount: Int,
    isListenerActive: Boolean,
    isBatteryUnrestricted: Boolean,
    isAlertActive: Boolean,
    onOpenListenerSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onTestVoice: () -> Unit
) {
    val todayPayments = remember(payments) { payments.filter { isToday(it.timestamp) } }
    val totalToday = remember(todayPayments) { todayPayments.sumOf { it.amount } }

    val pulse = if (isAlertActive) {
        rememberInfiniteTransition(label = "wave").animateFloat(
            initialValue = 0.25f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse),
            label = "pulse"
        ).value
    } else {
        0.35f
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF0A2E21), CardDark)))
                    .border(1.5.dp, NeonGreen.copy(alpha = 0.55f), RoundedCornerShape(22.dp))
                    .padding(18.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("आज की कमाई • NEXA PRO", color = NeonGold, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
                            Text(
                                "₹${String.format(Locale.US, "%,.0f", totalToday)}",
                                color = Color.White,
                                fontSize = 34.sp,
                                fontWeight = FontWeight.Black
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(NeonGreen.copy(alpha = 0.18f))
                                .clickable { onTestVoice() },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.VolumeUp, contentDescription = "Test", tint = NeonGreen)
                        }
                    }

                    Canvas(modifier = Modifier.fillMaxWidth().height(22.dp)) {
                        val bars = 18
                        val gap = size.width / bars
                        for (i in 0 until bars) {
                            val hFactor = ((i % 4) + 1) * 0.22f * pulse
                            val barH = size.height * hFactor.coerceIn(0.2f, 1f)
                            drawRoundRect(
                                color = NeonGreen,
                                topLeft = Offset(i * gap + 4f, (size.height - barH) / 2f),
                                size = Size(gap * 0.55f, barH),
                                cornerRadius = CornerRadius(6f, 6f)
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatChip("आज के ट्रांज़ैक्शन: ${todayPayments.size}", NeonGreen)
                        StatChip("ब्लॉक: $blockedCount", if (blockedCount > 0) DangerRed else TextMuted)
                    }
                }
            }
        }

        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(CardDark)
                    .border(1.dp, CardStroke, RoundedCornerShape(18.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("सर्विस हेल्थ गार्ड", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                HealthRow("Notification Listener", isListenerActive, onOpenListenerSettings)
                HealthRow("Battery Unrestricted", isBatteryUnrestricted, onOpenBatterySettings)
            }
        }

        item {
            val buckets = remember(todayPayments) {
                val arr = FloatArray(6)
                val cal = Calendar.getInstance()
                todayPayments.forEach {
                    cal.timeInMillis = it.timestamp
                    val slot = (cal.get(Calendar.HOUR_OF_DAY) / 4).coerceIn(0, 5)
                    arr[slot] += it.amount.toFloat()
                }
                arr
            }
            val maxVal = (buckets.maxOrNull() ?: 1f).coerceAtLeast(1f)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(CardDark)
                    .border(1.dp, CardStroke, RoundedCornerShape(18.dp))
                    .padding(14.dp)
            ) {
                Text("आज की कमाई का ग्राफ़ (4-घंटे के स्लॉट)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Spacer(Modifier.height(10.dp))
                Canvas(modifier = Modifier.fillMaxWidth().height(110.dp)) {
                    val slotW = size.width / buckets.size
                    buckets.forEachIndexed { idx, v ->
                        val h = (v / maxVal) * (size.height - 14f)
                        drawRoundRect(
                            color = if (v > 0f) NeonGold else CardStroke,
                            topLeft = Offset(idx * slotW + 10f, size.height - h.coerceAtLeast(6f)),
                            size = Size(slotW - 20f, h.coerceAtLeast(6f)),
                            cornerRadius = CornerRadius(8f, 8f)
                        )
                    }
                }
            }
        }
    }
}

private fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap? {
    return try {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            }
        }
        bmp
    } catch (_: Exception) {
        null
    }
}

@Composable
private fun FixedPaymentQrTab(
    upiId: String,
    merchantName: String,
    onSaveMerchant: (String, String) -> Unit,
    onTestVoice: (String) -> Unit
) {
    var fixedAmount by remember { mutableStateOf("500") }
    var editUpi by remember(upiId) { mutableStateOf(upiId) }
    var editName by remember(merchantName) { mutableStateOf(merchantName) }
    var showEditor by remember { mutableStateOf(upiId.isBlank()) }

    val presets = listOf("50", "100", "200", "500", "1000", "2000")
    val validUpi = editUpi.trim()
    val validName = editName.trim().ifBlank { "NEXA STORE" }
    val upiUri = remember(fixedAmount, validUpi, validName) {
        val amt = fixedAmount.toDoubleOrNull()?.takeIf { it > 0 }?.let { "&am=${String.format(Locale.US, "%.2f", it)}" } ?: ""
        "upi://pay?pa=${Uri.encode(validUpi)}&pn=${Uri.encode(validName)}&cu=INR$amt"
    }
    val qrBitmap = remember(upiUri, validUpi) {
        if (validUpi.contains("@")) generateQrBitmap(upiUri) else null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Fixed Payment QR & POS", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold)
            TextButton(onClick = { showEditor = !showEditor }) {
                Text(if (showEditor) "बंद करें" else "UPI बदलें", color = NeonGold)
            }
        }

        if (showEditor) {
            OutlinedTextField(
                value = editUpi,
                onValueChange = { editUpi = it.trim() },
                label = { Text("आपका UPI ID (उदा. shop@okaxis)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = editName,
                onValueChange = { editName = it },
                label = { Text("दुकान का नाम") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = {
                    onSaveMerchant(editUpi.trim(), validName)
                    showEditor = false
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("UPI सेव करें")
            }
        }

        // सभी 6 प्रीसेट बटन (2 पंक्तियाँ x 3)
        presets.chunked(3).forEach { rowItems ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                rowItems.forEach { amt ->
                    FilterChip(
                        selected = fixedAmount == amt,
                        onClick = { fixedAmount = amt },
                        label = { Text("₹$amt", fontWeight = FontWeight.Bold) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        OutlinedTextField(
            value = fixedAmount,
            onValueChange = { if (DecimalRegex.matches(it)) fixedAmount = it },
            label = { Text("कस्टम फिक्स्ड अमाउंट (₹)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(Color.White)
                .padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (qrBitmap != null) {
                Image(
                    bitmap = qrBitmap.asImageBitmap(),
                    contentDescription = "UPI QR",
                    modifier = Modifier.size(190.dp)
                )
            } else {
                Icon(Icons.Default.QrCode2, contentDescription = "Set UPI ID", tint = Color(0xFF94A3B8), modifier = Modifier.size(120.dp))
                Text("असली QR के लिए पहले सही UPI ID डालें", color = DangerRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(6.dp))
            Text("₹${fixedAmount.ifBlank { "Open" }}", color = Color.Black, fontSize = 26.sp, fontWeight = FontWeight.Black)
            Text(validName, color = Color(0xFF334155), fontSize = 13.sp, fontWeight = FontWeight.Bold)
            if (validUpi.isNotBlank()) {
                Text(validUpi, color = Color(0xFF64748B), fontSize = 11.sp)
            }
        }

        Button(
            onClick = {
                val amtText = fixedAmount.ifBlank { "100" }
                onTestVoice("NEXA SoundBox पर $amtText रुपये का फिक्स्ड पेमेंट प्राप्त हुआ")
            },
            modifier = Modifier.fillMaxWidth().height(50.dp),
            colors = ButtonDefaults.buttonColors(containerColor = NeonGreen, contentColor = BgDark)
        ) {
            Icon(Icons.Default.Verified, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("वॉइस अलर्ट टेस्ट करें", fontWeight = FontWeight.ExtraBold)
        }
    }
}

@Composable
private fun HistoryTab(payments: List<PaymentEvent>) {
    val ctx = LocalContext.current
    var filterApp by remember { mutableStateOf("All") }
    val hiLocale = remember { Locale.Builder().setLanguage("hi").setRegion("IN").build() }
    val fmt = remember(hiLocale) { SimpleDateFormat("dd MMM, hh:mm a", hiLocale) }
    val filtered = remember(payments, filterApp) {
        payments.filter { filterApp == "All" || it.appSource.equals(filterApp, ignoreCase = true) }
    }

    Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("पेमेंट हिस्ट्री (${filtered.size})", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = {
                val total = filtered.sumOf { it.amount }
                val summary = "NEXA SoundBox Report\nकुल राशि: ₹${String.format(Locale.US, "%,.0f", total)}\nट्रांज़ैक्शन: ${filtered.size}"
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, summary)
                }
                ctx.startActivity(Intent.createChooser(send, "समरी शेयर करें"))
            }) {
                Text("शेयर करें", color = NeonGold, fontWeight = FontWeight.Bold)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(vertical = 8.dp)) {
            listOf("All", "PhonePe", "GPay", "Paytm", "BHIM").forEach { app ->
                FilterChip(
                    selected = filterApp == app,
                    onClick = { filterApp = app },
                    label = { Text(app, fontSize = 11.5.sp) }
                )
            }
        }

        if (filtered.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("इस फ़िल्टर के लिए कोई पेमेंट नहीं मिला", color = TextMuted, fontSize = 14.sp)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(
                    items = filtered,
                    key = { idx, p -> "${p.id}_${p.timestamp}_$idx" }
                ) { _, p ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(CardDark)
                            .border(1.dp, CardStroke, RoundedCornerShape(14.dp))
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(p.sender.ifBlank { p.appSource }, color = Color.White, fontWeight = FontWeight.Bold)
                            Text("${p.appSource} • ${p.verifiedBy} • ${fmt.format(Date(p.timestamp))}", color = TextMuted, fontSize = 11.sp)
                        }
                        Text(
                            "+₹${String.format(Locale.US, "%,.0f", p.amount)}",
                            color = NeonGreen,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(
    settings: VoiceSettings,
    onChange: (VoiceSettings) -> Unit,
    onTestVoice: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("वॉइस और ऑटोमेशन सेटिंग्स", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("हिंदी", "English", "Hinglish").forEach { l ->
                FilterChip(
                    selected = settings.language == l,
                    onClick = { onChange(settings.copy(language = l)) },
                    label = { Text(l) }
                )
            }
        }

        Text("आवाज़ की स्पीड: ${String.format(Locale.US, "%.1fx", settings.speed)}", color = Color.White)
        Slider(
            value = settings.speed,
            onValueChange = { onChange(settings.copy(speed = it)) },
            valueRange = 0.7f..1.5f
        )

        Text("आवाज़ की पिच: ${String.format(Locale.US, "%.1fx", settings.pitch)}", color = Color.White)
        Slider(
            value = settings.pitch,
            onValueChange = { onChange(settings.copy(pitch = it)) },
            valueRange = 0.7f..1.4f
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(CardDark)
                .padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Quiet Hours (रात में ऑटो-म्यूट)", color = Color.White, fontWeight = FontWeight.Bold)
                Text("रात 11:00 से सुबह 6:00 तक शांत", color = TextMuted, fontSize = 12.sp)
            }
            Switch(
                checked = settings.quietHoursEnabled,
                onCheckedChange = { onChange(settings.copy(quietHoursEnabled = it)) }
            )
        }

        Button(
            onClick = onTestVoice,
            modifier = Modifier.fillMaxWidth().height(48.dp),
            colors = ButtonDefaults.buttonColors(containerColor = NeonGold, contentColor = BgDark)
        ) {
            Text("टेस्ट अनाउंसमेंट सुनें", fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun StatChip(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text, color = color, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun HealthRow(title: String, ok: Boolean, onFix: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = if (ok) Color.White else NeonGold, fontSize = 13.5.sp)
        if (ok) {
            Text("ACTIVE ✓", color = NeonGreen, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        } else {
            TextButton(onClick = onFix) { Text("चालू करें →", color = DangerRed, fontWeight = FontWeight.Bold) }
        }
    }
}
