package com.ecran.app

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

class Pal(val bg: Color, val ink: Color, val muted: Color, val line: Color)
class Meta(val name: String, val icon: ImageBitmap?, val cat: String)
class Hist(
    val apps: Map<LocalDate, Map<String, Long>>,
    val hours: Map<LocalDate, List<Long>>,
    val meta: Map<String, Meta>
)

class MainActivity : ComponentActivity() {
    private var resumes by mutableIntStateOf(0)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { App(this, resumes) }
    }
    override fun onResume() {
        super.onResume()
        resumes++
    }
}

/* ======================= DONNÉES ======================= */

@Suppress("DEPRECATION")
fun hasAccess(ctx: Context): Boolean {
    val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    return ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) ==
        AppOpsManager.MODE_ALLOWED
}

@Suppress("DEPRECATION")
fun catOf(ai: ApplicationInfo): String {
    if ((ai.flags and ApplicationInfo.FLAG_IS_GAME) != 0 || ai.category == ApplicationInfo.CATEGORY_GAME) return "Jeux"
    return when (ai.category) {
        ApplicationInfo.CATEGORY_AUDIO -> "Musique"
        ApplicationInfo.CATEGORY_VIDEO -> "Vidéo"
        ApplicationInfo.CATEGORY_IMAGE -> "Photo"
        ApplicationInfo.CATEGORY_SOCIAL -> "Réseaux"
        ApplicationInfo.CATEGORY_NEWS -> "Actualités"
        ApplicationInfo.CATEGORY_MAPS -> "Cartes"
        ApplicationInfo.CATEGORY_PRODUCTIVITY -> "Productivité"
        else -> "Autres"
    }
}

val metaCache = ConcurrentHashMap<String, Meta>()

@Suppress("DEPRECATION")
fun metaOf(pm: PackageManager, p: String): Meta = metaCache.getOrPut(p) {
    try {
        val ai = pm.getApplicationInfo(p, 0)
        val icon = try { pm.getApplicationIcon(ai).toBitmap(96, 96).asImageBitmap() } catch (t: Throwable) { null }
        Meta(pm.getApplicationLabel(ai).toString(), icon, catOf(ai))
    } catch (t: Throwable) {
        Meta(p.substringAfterLast('.'), null, "Autres")
    }
}

fun parseApps(s: String?): Map<String, Long> =
    if (s.isNullOrEmpty()) emptyMap()
    else s.split(";").mapNotNull {
        val i = it.indexOf('=')
        if (i < 0) null else it.substring(0, i) to (it.substring(i + 1).toLongOrNull() ?: 0L)
    }.toMap()

fun addSpan(out: LongArray, dayStart: Long, a: Long, b: Long) {
    var t = maxOf(a, dayStart)
    while (t < b) {
        val h = ((t - dayStart) / 3_600_000L).toInt()
        if (h > 23) break
        val end = minOf(b, dayStart + (h + 1) * 3_600_000L)
        out[h] += end - t
        t = end
    }
}

/* Temps d'utilisation heure par heure, reconstitué depuis les évènements Android. */
fun hourly(usm: UsageStatsManager, s: Long, e: Long, ok: (String) -> Boolean): LongArray {
    val out = LongArray(24)
    val open = HashMap<String, Long>()
    fun close(key: String, end: Long) {
        val st = open.remove(key) ?: return
        addSpan(out, s, st, end)
    }
    val ev = usm.queryEvents(s, e)
    val x = UsageEvents.Event()
    while (ev.hasNextEvent()) {
        ev.getNextEvent(x)
        val p = x.packageName ?: continue
        val key = p + "/" + (x.className ?: "")
        when (x.eventType) {
            1 -> if (ok(p) && !open.containsKey(key)) open[key] = x.timeStamp       // app au premier plan
            2, 23 -> close(key, x.timeStamp)                                        // app en pause / arrêtée
            16 -> open.keys.toList().forEach { close(it, x.timeStamp) }             // écran éteint
        }
    }
    open.keys.toList().forEach { close(it, e) }
    return out
}

/* Met à jour l'historique enregistré sur le téléphone puis le relit. */
fun sync(ctx: Context, full: Boolean): Hist {
    val sp = ctx.getSharedPreferences("ecran_days", Context.MODE_PRIVATE)
    val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    val pm = ctx.packageManager
    val zone = ZoneId.systemDefault()
    fun ms(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
    val today = LocalDate.now()
    val launchable = HashMap<String, Boolean>()
    @Suppress("DEPRECATION")
    fun ok(p: String) = launchable.getOrPut(p) { p != ctx.packageName && pm.getLaunchIntentForPackage(p) != null }

    val ed = sp.edit()
    for (i in 0..(if (full) 30 else 0)) {
        val d = today.minusDays(i.toLong())
        val s = ms(d)
        val e = if (i == 0) System.currentTimeMillis() else ms(d.plusDays(1))
        val hasA = sp.contains("a:$d")
        val hasH = sp.contains("h:$d")

        if (i <= 1 || !hasA) {
            val m = usm.queryAndAggregateUsageStats(s, e)
                .filter { ok(it.key) && it.value.totalTimeInForeground >= 30_000 }
            val total = m.values.sumOf { it.totalTimeInForeground }
            val old = parseApps(sp.getString("a:$d", null)).values.sum()
            if (i == 0 || total >= old) {
                ed.putString("a:$d", m.entries
                    .sortedByDescending { it.value.totalTimeInForeground }
                    .joinToString(";") { "${it.key}=${it.value.totalTimeInForeground}" })
            }
        }
        if (i <= 1 || !hasH) {
            val h = hourly(usm, s, e) { p -> ok(p) }
            if (i == 0 || h.sum() > 0 || !hasH) ed.putString("h:$d", h.joinToString(","))
        }
    }
    ed.apply()

    val apps = HashMap<LocalDate, Map<String, Long>>()
    val hours = HashMap<LocalDate, List<Long>>()
    for ((k, v) in sp.all) {
        val str = v as? String ?: continue
        try {
            if (k.startsWith("a:")) apps[LocalDate.parse(k.substring(2))] = parseApps(str)
            else if (k.startsWith("h:")) hours[LocalDate.parse(k.substring(2))] = str.split(",").map { it.toLong() }
        } catch (t: Throwable) { }
    }
    val meta = apps.values.flatMap { it.keys }.toSet().associateWith { metaOf(pm, it) }
    return Hist(apps, hours, meta)
}

fun fmt(ms: Long): String {
    val m = ms / 60000
    val h = m / 60
    val mm = m % 60
    return if (h > 0) "$h h ${"%02d".format(mm)}" else "$m min"
}

/* ======================= INTERFACE ======================= */

@Composable
fun T(
    s: String, col: Color, size: Int, w: FontWeight = FontWeight.Normal,
    modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start
) = BasicText(
    s, modifier, TextStyle(color = col, fontSize = size.sp, fontWeight = w, textAlign = align),
    overflow = TextOverflow.Ellipsis, maxLines = 1
)

@Composable
fun App(ctx: Context, resumes: Int) {
    val dark = isSystemInDarkTheme()
    val c = if (dark) Pal(Color.Black, Color(0xFFF2F2F4), Color(0xFF7C7C82), Color(0xFF1F1F21))
    else Pal(Color.White, Color(0xFF1C1C1E), Color(0xFF8E8E93), Color(0xFFECECEC))

    var allowed by remember { mutableStateOf(false) }
    var hist by remember { mutableStateOf<Hist?>(null) }

    LaunchedEffect(resumes) {
        allowed = hasAccess(ctx)
        var full = true
        while (allowed) {
            hist = withContext(Dispatchers.Default) { sync(ctx, full) }
            full = false
            delay(30_000)
        }
    }

    Box(Modifier.fillMaxSize().background(c.bg).systemBarsPadding()) {
        val h = hist
        if (!allowed) Permission(ctx, c) else if (h != null) Content(h, c)
    }
}

@Composable
fun Permission(ctx: Context, c: Pal) {
    Column(
        Modifier.fillMaxSize().padding(40.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BasicText(
            "Autorisez l’accès au temps d’utilisation",
            style = TextStyle(color = c.ink, fontSize = 22.sp, fontWeight = FontWeight.Light, textAlign = TextAlign.Center)
        )
        Spacer(Modifier.height(14.dp))
        BasicText(
            "Écran lit uniquement la durée passée sur chaque application. Rien ne quitte votre téléphone.",
            style = TextStyle(color = c.muted, fontSize = 15.sp, textAlign = TextAlign.Center)
        )
        Spacer(Modifier.height(32.dp))
        Box(
            Modifier.clip(RoundedCornerShape(27.dp)).background(c.ink)
                .clickable { ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                .padding(horizontal = 32.dp, vertical = 16.dp)
        ) { T("Ouvrir les réglages", c.bg, 16, FontWeight.Medium) }
    }
}

@Composable
fun Big(ms: Long, c: Pal) {
    val m = ms / 60000
    Row(verticalAlignment = Alignment.Bottom) {
        if (m >= 60) {
            T("${m / 60}", c.ink, 56, FontWeight.Light)
            T(" h ", c.muted, 18, FontWeight.Light, Modifier.padding(bottom = 8.dp))
            T("%02d".format(m % 60), c.ink, 56, FontWeight.Light)
        } else {
            T("$m", c.ink, 56, FontWeight.Light)
            T(" min", c.muted, 18, FontWeight.Light, Modifier.padding(bottom = 8.dp))
        }
    }
}

@Composable
fun Curve(values: List<Long>, labels: List<String>, sel: Int, c: Pal, onTap: ((Int) -> Unit)?) {
    val n = values.size
    val tm = rememberTextMeasurer()
    val labelStyle = TextStyle(fontSize = 11.sp)
    val tapMod = if (onTap != null && n > 1) Modifier.pointerInput(n, onTap) {
        detectTapGestures { o ->
            val padX = 8.dp.toPx()
            val w = size.width - 2 * padX
            onTap((((o.x - padX) / w) * (n - 1)).roundToInt().coerceIn(0, n - 1))
        }
    } else Modifier

    Canvas(Modifier.fillMaxWidth().height(190.dp).then(tapMod)) {
        val padX = 8.dp.toPx()
        val top = 14.dp.toPx()
        val bottom = size.height - 28.dp.toPx()
        val w = size.width - 2 * padX
        val maxV = maxOf(values.maxOrNull() ?: 0L, 1L).toFloat() * 1.1f
        fun xAt(i: Int) = padX + if (n == 1) w / 2 else w * i / (n - 1)
        fun yAt(v: Long) = bottom - (bottom - top) * (v / maxV)

        drawLine(c.line, Offset(0f, bottom), Offset(size.width, bottom), 1.dp.toPx())

        if (n > 1) {
            val path = Path()
            path.moveTo(xAt(0), yAt(values[0]))
            for (i in 1 until n) {
                val mx = (xAt(i - 1) + xAt(i)) / 2f
                path.cubicTo(mx, yAt(values[i - 1]), mx, yAt(values[i]), xAt(i), yAt(values[i]))
            }
            drawPath(path, c.ink, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        if (sel in 0 until n) {
            drawLine(c.line, Offset(xAt(sel), top), Offset(xAt(sel), bottom), 1.dp.toPx())
            drawCircle(c.ink, 4.dp.toPx(), Offset(xAt(sel), yAt(values[sel])))
        }
        labels.forEachIndexed { i, l ->
            if (l.isNotEmpty()) {
                val r = tm.measure(l, labelStyle)
                val x = (xAt(i) - r.size.width / 2f).coerceIn(0f, size.width - r.size.width)
                drawText(textLayoutResult = r, color = c.muted, topLeft = Offset(x, bottom + 8.dp.toPx()))
            }
        }
    }
}

@Composable
fun Content(h: Hist, c: Pal) {
    val today = LocalDate.now()
    var mode by remember { mutableIntStateOf(0) }
    var anchor by remember { mutableStateOf(today) }
    val a = if (anchor.isAfter(today)) today else anchor

    val days: List<LocalDate> = when (mode) {
        0 -> listOf(a)
        1 -> {
            val s = a.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            (0L..6L).map { s.plusDays(it) }
        }
        else -> {
            val s = a.withDayOfMonth(1)
            (0L until a.lengthOfMonth().toLong()).map { s.plusDays(it) }
        }
    }
    fun total(d: LocalDate): Long = h.apps[d]?.values?.sum() ?: 0L
    val totals = days.map { total(it) }
    val sum = totals.sum()

    val agg = HashMap<String, Long>()
    for (d in days) h.apps[d]?.forEach { (p, ms) -> agg[p] = (agg[p] ?: 0L) + ms }
    val cats = agg.entries
        .groupBy { h.meta[it.key]?.cat ?: "Autres" }
        .mapValues { e -> e.value.sumOf { it.value } }
        .toList().filter { it.second >= 60_000 }.sortedByDescending { it.second }
    val appList = agg.entries.filter { it.value >= 60_000 }.sortedByDescending { it.value }
    val maxCat = (cats.firstOrNull()?.second ?: 1L).toFloat()
    val maxApp = (appList.firstOrNull()?.value ?: 1L).toFloat()

    val chart: Triple<List<Long>, List<String>, Int> = when (mode) {
        0 -> Triple(h.hours[a] ?: List(24) { 0L }, List(24) { if (it % 6 == 0) "${it}h" else "" }, -1)
        1 -> Triple(
            totals,
            days.map { it.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, Locale.FRENCH).take(1).uppercase() },
            days.indexOf(today)
        )
        else -> Triple(
            totals,
            days.map { if (it.dayOfMonth % 7 == 1) "${it.dayOfMonth}" else "" },
            days.indexOf(today)
        )
    }

    val short = DateTimeFormatter.ofPattern("d MMM", Locale.FRENCH)
    val label = when (mode) {
        0 -> a.format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.FRENCH))
        1 -> days.first().format(short) + " – " + days.last().format(short)
        else -> a.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.FRENCH))
    }
    val withData = days.filter { !it.isAfter(today) && total(it) > 0 }
    val sub = if (mode != 0 && withData.isNotEmpty()) "${fmt(sum / withData.size)} par jour en moyenne" else ""
    val canNext = days.last().isBefore(today)

    fun shift(dir: Long) {
        val n = when (mode) { 0 -> a.plusDays(dir); 1 -> a.plusWeeks(dir); else -> a.plusMonths(dir) }
        anchor = if (n.isAfter(today)) today else n
    }
    val tapFn: (Int) -> Unit = { i ->
        val d = days[i]
        if (!d.isAfter(today)) { anchor = d; mode = 0 }
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(horizontal = 28.dp, vertical = 20.dp)
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                listOf("Jour", "Semaine", "Mois").forEachIndexed { i, s ->
                    Box(Modifier.clickable { mode = i }.padding(vertical = 8.dp)) {
                        T(s, if (i == mode) c.ink else c.muted, 16, if (i == mode) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Box(Modifier.size(44.dp).clickable { shift(-1) }, contentAlignment = Alignment.Center) { T("‹", c.ink, 28, FontWeight.Light) }
                T(label, c.ink, 16)
                Box(Modifier.size(44.dp).clickable(enabled = canNext) { shift(1) }, contentAlignment = Alignment.Center) {
                    T("›", if (canNext) c.ink else c.line, 28, FontWeight.Light)
                }
            }
            Spacer(Modifier.height(20.dp))
            Big(sum, c)
            if (sub.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                T(sub, c.muted, 14)
            }
            Spacer(Modifier.height(24.dp))
            Curve(chart.first, chart.second, chart.third, c, if (mode == 0) null else tapFn)
            if (mode == 0 && sum > 0 && chart.first.sum() == 0L) {
                Spacer(Modifier.height(8.dp))
                T("Détail par heure indisponible pour ce jour", c.muted, 13)
            }
            Spacer(Modifier.height(28.dp))
        }

        if (sum == 0L) {
            item { T("Aucune donnée pour cette période", c.muted, 14) }
        }

        if (mode != 0 && withData.isNotEmpty()) {
            val maxDay = (withData.maxOf { total(it) }).toFloat()
            val dayFmt = DateTimeFormatter.ofPattern("EEEE d", Locale.FRENCH)
            item { Box(Modifier.fillMaxWidth()) { T("Jours", c.muted, 13) } }
            items(withData.reversed()) { d ->
                UseRow(null, false, d.format(dayFmt), total(d), total(d) / maxDay, c) { anchor = d; mode = 0 }
            }
            item { Spacer(Modifier.height(28.dp)) }
        }

        if (cats.isNotEmpty()) {
            item { Box(Modifier.fillMaxWidth()) { T("Catégories", c.muted, 13) } }
            items(cats) { (name, ms) -> UseRow(null, false, name, ms, ms / maxCat, c) }
            item { Spacer(Modifier.height(28.dp)) }
        }

        if (appList.isNotEmpty()) {
            item { Box(Modifier.fillMaxWidth()) { T("Applications", c.muted, 13) } }
            items(appList) { e ->
                val m = h.meta[e.key]
                UseRow(m?.icon, true, m?.name ?: e.key, e.value, e.value / maxApp, c)
            }
        }
    }
}

@Composable
fun UseRow(
    icon: ImageBitmap?, withIcon: Boolean, name: String, ms: Long, frac: Float, c: Pal,
    onClick: (() -> Unit)? = null
) {
    val base = Modifier.fillMaxWidth()
    val mod = (if (onClick != null) base.clickable { onClick() } else base).padding(vertical = 10.dp)
    Column(mod) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (withIcon) {
                if (icon != null) Image(icon, null, Modifier.size(36.dp).clip(RoundedCornerShape(9.dp)))
                else Box(Modifier.size(36.dp).clip(RoundedCornerShape(9.dp)).background(c.line))
                Spacer(Modifier.width(14.dp))
            }
            T(name, c.ink, 16, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            T(fmt(ms), c.muted, 15)
        }
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth().height(2.dp).background(c.line)) {
            Box(Modifier.fillMaxWidth(frac.coerceIn(0.01f, 1f)).fillMaxHeight().background(c.ink))
        }
    }
}
