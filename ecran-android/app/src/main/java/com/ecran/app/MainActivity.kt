package com.ecran.app

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

const val GOAL = 3L * 3600_000L

class Pal(val bg: Color, val ink: Color, val muted: Color, val line: Color, val alert: Color)
class AppUse(val name: String, val icon: ImageBitmap?, val ms: Long, val cat: String)
class Data(val today: List<AppUse>, val week: List<Long>, val labels: List<String>)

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

/* ---------- données ---------- */

@Suppress("DEPRECATION")
fun hasAccess(ctx: Context): Boolean {
    val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    return ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) ==
        AppOpsManager.MODE_ALLOWED
}

fun dayStart(back: Int): Long {
    val c = Calendar.getInstance()
    c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
    c.add(Calendar.DAY_OF_YEAR, -back)
    return c.timeInMillis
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

@Suppress("DEPRECATION")
fun load(ctx: Context): Data {
    val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    val pm = ctx.packageManager
    val now = System.currentTimeMillis()
    val launchable = HashMap<String, Boolean>()
    fun ok(p: String) = launchable.getOrPut(p) { p != ctx.packageName && pm.getLaunchIntentForPackage(p) != null }

    val week = ArrayList<Long>()
    val labels = ArrayList<String>()
    var today = emptyList<AppUse>()
    val fr = SimpleDateFormat("EEE", Locale.FRENCH)

    for (i in 6 downTo 0) {
        val s = dayStart(i)
        val e = if (i == 0) now else dayStart(i - 1)
        val m = usm.queryAndAggregateUsageStats(s, e).filter { ok(it.key) && it.value.totalTimeInForeground > 0 }
        week.add(m.values.sumOf { it.totalTimeInForeground })
        labels.add(fr.format(Date(s)).take(1).uppercase())
        if (i == 0) {
            today = m.entries
                .sortedByDescending { it.value.totalTimeInForeground }
                .filter { it.value.totalTimeInForeground >= 60_000 }
                .mapIndexedNotNull { idx, en ->
                    try {
                        val ai = pm.getApplicationInfo(en.key, 0)
                        val icon = if (idx < 40) {
                            try { pm.getApplicationIcon(ai).toBitmap(96, 96).asImageBitmap() } catch (t: Throwable) { null }
                        } else null
                        AppUse(pm.getApplicationLabel(ai).toString(), icon, en.value.totalTimeInForeground, catOf(ai))
                    } catch (t: Throwable) { null }
                }
        }
    }
    return Data(today, week, labels)
}

fun fmt(ms: Long): String {
    val m = ms / 60000
    val h = m / 60
    val mm = m % 60
    return if (h > 0) "$h h ${"%02d".format(mm)}" else "$mm min"
}

/* ---------- interface ---------- */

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
    val c = if (dark) Pal(Color.Black, Color(0xFFF2F2F4), Color(0xFF7C7C82), Color(0xFF1F1F21), Color(0xFFFF6369))
    else Pal(Color.White, Color(0xFF1C1C1E), Color(0xFF8E8E93), Color(0xFFECECEC), Color(0xFFE5484D))

    var allowed by remember { mutableStateOf(false) }
    var data by remember { mutableStateOf<Data?>(null) }

    LaunchedEffect(resumes) {
        allowed = hasAccess(ctx)
        while (allowed) {
            data = withContext(Dispatchers.Default) { load(ctx) }
            delay(30_000)
        }
    }

    Box(Modifier.fillMaxSize().background(c.bg).systemBarsPadding()) {
        val d = data
        if (!allowed) Permission(ctx, c) else if (d != null) Content(d, c)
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
fun Content(d: Data, c: Pal) {
    val total = d.today.sumOf { it.ms }
    val cats = d.today.groupBy { it.cat }.map { it.key to it.value.sumOf { a -> a.ms } }.sortedByDescending { it.second }
    val maxApp = (d.today.firstOrNull()?.ms ?: 1L).toFloat()
    val maxCat = (cats.firstOrNull()?.second ?: 1L).toFloat()
    val weekMax = maxOf(d.week.maxOrNull() ?: 1L, GOAL).toFloat()
    val over = total > GOAL
    val accent = if (over) c.alert else c.ink
    val dateText = SimpleDateFormat("EEEE d MMMM", Locale.FRENCH).format(Date())

    LazyColumn(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(horizontal = 28.dp, vertical = 28.dp)
    ) {
        item { T(dateText, c.muted, 15) }

        item {
            Spacer(Modifier.height(36.dp))
            Box(Modifier.size(260.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val sw = 2.dp.toPx()
                    val sz = Size(size.width - sw, size.height - sw)
                    val tl = Offset(sw / 2, sw / 2)
                    drawArc(c.line, 0f, 360f, false, tl, sz, style = Stroke(sw))
                    drawArc(accent, -90f, 360f * (total / GOAL.toFloat()).coerceIn(0f, 1f), false, tl, sz,
                        style = Stroke(sw, cap = StrokeCap.Round))
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val m = total / 60000
                    Row(verticalAlignment = Alignment.Bottom) {
                        if (m >= 60) {
                            T("${m / 60}", accent, 56, FontWeight.Light)
                            T(" h ", c.muted, 18, FontWeight.Light, Modifier.padding(bottom = 8.dp))
                            T("%02d".format(m % 60), accent, 56, FontWeight.Light)
                        } else {
                            T("$m", accent, 56, FontWeight.Light)
                            T(" min", c.muted, 18, FontWeight.Light, Modifier.padding(bottom = 8.dp))
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    T(if (over) "Objectif dépassé de ${fmt(total - GOAL)}" else "sur ${fmt(GOAL)}", if (over) c.alert else c.muted, 14)
                }
            }
            Spacer(Modifier.height(36.dp))
        }

        item {
            Row(Modifier.fillMaxWidth().height(72.dp), verticalAlignment = Alignment.Bottom) {
                d.week.forEachIndexed { i, v ->
                    Box(Modifier.weight(1f), contentAlignment = Alignment.BottomCenter) {
                        Box(
                            Modifier.width(4.dp).height(maxOf(2f, 72f * v / weekMax).dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(c.ink.copy(alpha = if (i == 6) 1f else 0.16f))
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth()) {
                d.labels.forEachIndexed { i, l ->
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        T(l, if (i == 6) c.ink else c.muted, 12, if (i == 6) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
            val avg = d.week.sum() / 7
            if (avg > 0) {
                Spacer(Modifier.height(18.dp))
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    T("Moyenne sur 7 jours : ${fmt(avg)}", c.muted, 13)
                }
            }
            Spacer(Modifier.height(36.dp))
        }

        item { Box(Modifier.fillMaxWidth()) { T("Catégories", c.muted, 13) } }
        items(cats) { (name, ms) -> UseRow(null, name, ms, ms / maxCat, c) }

        item {
            Spacer(Modifier.height(28.dp))
            Box(Modifier.fillMaxWidth()) { T("Applications", c.muted, 13) }
        }
        items(d.today) { a -> UseRow(a.icon, a.name, a.ms, a.ms / maxApp, c) }
    }
}

@Composable
fun UseRow(icon: ImageBitmap?, name: String, ms: Long, frac: Float, c: Pal) {
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Image(icon, null, Modifier.size(36.dp).clip(RoundedCornerShape(9.dp)))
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
