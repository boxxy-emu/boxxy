package com.boxxy.companion.halo

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.boxxy.R
import com.boxxy.companion.GameCompanion
import com.boxxy.companion.PanelLook
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** How a game's lower screen looks: after its own HUD. */
internal class HaloStyle(
    val look: PanelLook,
    val map: HaloMapColours,
    /** Behind everything outside a level; whether it has the screen to itself, and the game's disc. */
    val scene: @Composable (Boolean, String) -> Unit,
    val hud: @Composable (HaloVitals?, HaloVehicle?, String, String, TextStyle) -> Unit,
    /** The campaign list's share of the screen's width, beside the [scene]. */
    val listWidth: Float = 0.47f,
)

/** One of the Halo games: what the companion needs to know of it. */
internal class HaloGame(
    /** As in "all of Halo". */
    val name: String,
    /** Its files' name under the app's "companion" folder. */
    val folder: String,
    /** The campaign's levels in order, by map name. */
    val levels: Map<String, String>,
    val style: HaloStyle,
    val source: () -> HaloSource,
)

/**
 * Halo's companion, and Halo 2's: a map of the loaded section, revealed room by room as the
 * player goes, in the hologram look of Halo's own HUD.
 *
 * A thread reads the game ~10 times a second ([HaloLive]): level, section,
 * room, position, facing.  A new section's geometry is built from its BSP in
 * RAM ([HaloSection.load]); entering a room reveals all of it, except the huge
 * outdoor areas, which appear within [SIGHT] of where the player has been.
 * What has been revealed is kept per section, and between sessions ([RevealStore]).
 * Holding a finger on the map offers to clear it.
 */
class HaloCompanion internal constructor(private val context: Context, private val game: HaloGame,
                                       private val disc: String) : GameCompanion {
    override val tabTitle = "Map"
    override val tabIcon = R.drawable.ic_panel_map
    override val look get() = game.style.look
    private val ink = look.ink
    private val text = look.text
    private val background = look.background

    private val model = HaloMapModel(game.style.map).also { it.onLongPress = { main.post { askClear.value = true } } }
    private val main = Handler(Looper.getMainLooper())
    private val level = mutableStateOf("")
    private val area = mutableStateOf("")
    private val objective = mutableStateOf("")
    /** Distance to the nearest waypoint, as the game's HUD writes it. */
    private val distance = mutableStateOf("")
    /** In a vehicle: its speed, and in one that flies the height above what is below; "" otherwise. */
    private val speed = mutableStateOf("")
    private val altitude = mutableStateOf("")
    private val vehicle = mutableStateOf<HaloVehicle?>(null)
    private val vitals = mutableStateOf<HaloVitals?>(null)
    private val status = mutableStateOf("")
    /** Outside a level: [HaloIdle] instead of the map. */
    private val idle = mutableStateOf(true)
    private val profileStore = ProfileStore(java.io.File(context.filesDir, "companion/${game.folder}_profile"))
    private val profile = mutableStateOf<HaloProfile?>(null)
    private val askClear = mutableStateOf(false)
    private val store = RevealStore(java.io.File(context.filesDir, "companion/${game.folder}"))
    /** A clear asked for from the UI, done on the map thread: [CLEAR_AREA] or [CLEAR_ALL]. */
    @Volatile private var clearRequest = 0

    @Volatile private var running = false
    private var thread: Thread? = null

    /** Revealed rooms and seen vertices, per "map/section". */
    private class Reveal(val rooms: BooleanArray, val seen: BooleanArray) {
        constructor(clusters: Int, verts: Int) : this(BooleanArray(clusters), BooleanArray(verts))
        var lastSight: FloatArray? = null
        /** Changed since last saved. */
        var dirty = false
        var savedAt = 0L
    }

    private fun reveal(key: String, sec: HaloSection): Reveal = reveals.getOrPut(key) {
        val clusters = sec.clusters; val verts = sec.verts.size / 3
        val saved = store.load(key, clusters, verts) ?: return@getOrPut Reveal(clusters, verts)
        Reveal(saved.rooms, saved.seen).also { r ->
            for (c in 0 until clusters) if (r.rooms[c]) for (b in sec.below(c)) if (!r.rooms[b]) enter(sec, r, b)
        }
    }

    private fun saveDirty(force: Boolean) {
        val now = System.currentTimeMillis()
        for ((key, r) in reveals) if (r.dirty && (force || now - r.savedAt > SAVE_EVERY_MS)) {
            store.save(key, r.rooms, r.seen); r.dirty = false; r.savedAt = now
        }
    }
    private val reveals = HashMap<String, Reveal>()

    override fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "halo-map").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        // The thread saves what it has on its way out; give it a moment to.
        thread?.let { it.interrupt(); try { it.join(500) } catch (_: InterruptedException) {} }
        thread = null
    }

    private fun loop() {
        val live = game.source()
        var section: HaloSection? = null
        var floors: HaloFloors? = null
        var lastPos: FloatArray? = null
        var lastMarkerCounts: Map<HaloMarkerKind, Int>? = null
        /* The trail: positions every TRAIL_STEP of movement, at most
         * TRAIL_LENGTH of path, cleared on a new section or a jump. */
        val trail = ArrayDeque<FloatArray>()
        var trailKey: String? = null
        var key: String? = null
        var lastVitals: HaloVitals? = null
        var known = profileStore.load()
        main.post { profile.value = known }
        var profileAt = 0L
        try { while (running) {
            try {
                when (clearRequest) {
                    CLEAR_AREA -> key?.let { reveals.remove(it); store.delete(it) }
                    CLEAR_ALL -> { reveals.clear(); store.deleteAll() }
                }
                if (clearRequest != 0) { clearRequest = 0; model.scene = null; lastPos = null }
                val snap = live.tick()
                val v = snap?.vitals
                if (v != lastVitals) { lastVitals = v; main.post { vitals.value = v } }
                if (snap != null && System.currentTimeMillis() - profileAt > 1000) {
                    profileAt = System.currentTimeMillis()
                    val p = live.profile()
                    if (p != null && p != known) {
                        known = p; profileStore.save(p)
                        main.post { profile.value = p }
                        Log.i(TAG, "profile: ${p.done.count { it }} levels finished, last ${p.last}")
                    }
                }
                if (snap == null) {
                    post("", "", "", away = true)
                } else {
                    val ref = snap.section
                    if (ref != null && (section == null || section.ref != ref)) {
                        val t0 = System.nanoTime()
                        section = live.load(ref)
                        Log.i(TAG, "section ${snap.map}/${ref.name}: " + (section?.let {
                            "${it.tris} faces, ${it.edges} edges, ${it.clusters} rooms" } ?: "did not parse") +
                            " in ${(System.nanoTime() - t0) / 1_000_000} ms")
                        model.scene = null; model.ground = null; model.under = null; model.movers = emptyList()
                        lastPos = null
                        val t1 = System.nanoTime()
                        floors = section?.let { HaloFloors(it) }
                        Log.i(TAG, "floors in ${(System.nanoTime() - t1) / 1_000_000} ms")
                    }
                    val sec = section?.takeIf { ref != null && it.ref == ref && it.tris > 0 }
                    if (snap.map == "ui") {                      // the main menu is a level too, with nothing in it
                        model.scene = null; model.changed()
                        post("", "", "", away = true)
                    } else if (sec == null) {
                        post(levelName(snap.map), "", if (ref == null) "" else "No map for this area", away = ref == null)
                    } else {
                        key = "${snap.map}/${sec.ref.name}"
                        val r = reveal(key, sec)
                        var rebuild = model.scene?.section !== sec
                        val pos = snap.pos
                        var groundChanged = false
                        if (pos != null) {
                            val t2 = System.nanoTime()
                            /* In flight there is no one ground to follow: over bridges and
                             * ledges it kept changing.  The map is cut at the flyer's height. */
                            val g = if (snap.flying) null else floors?.update(pos, System.currentTimeMillis())
                            // Over nothing at all, the last height stays.
                            model.under = if (snap.flying) floors?.under(pos) ?: model.under else null
                            if (g !== model.ground) {
                                model.ground = g
                                Log.i(TAG, "ground from ${pos.joinToString { "%.1f".format(it) }}: " +
                                      "${g?.w} x ${g?.h} in ${(System.nanoTime() - t2) / 1_000_000} ms")
                                groundChanged = true
                            }
                        }
                        if (pos != null) {
                            val c = snap.cluster
                            if (c in 0 until sec.clusters && !r.rooms[c] && !sec.boundary[c]) {
                                enter(sec, r, c)
                                rebuild = true; r.dirty = true
                            }
                            // Out in a huge outdoor area: the ground around the player, as they move.
                            if (c in 0 until sec.clusters && sec.roomDiagonal(c) >= BIG_ROOM &&
                                (r.lastSight == null || dist(r.lastSight!!, pos) > 1.5f)) {
                                r.lastSight = pos.copyOf()
                                if (revealSight(sec, r, pos, snap.flying)) { rebuild = true; r.dirty = true }
                            }
                        }
                        if (rebuild) {
                            model.scene = buildScene(sec, r)
                            Log.i(TAG, "rooms ${r.rooms.count { it }} revealed (in ${snap.cluster}) at " +
                                  pos?.joinToString { "%.1f".format(it) } + ": " +
                                  "${model.scene!!.lines.size / 2} edges, ${model.scene!!.depth.size / 3} faces")
                        }
                        // The player nowhere in this section, and none of it explored: a cutscene, or loading.
                        val nowhere = r.rooms.none { it } && snap.cluster !in 0 until sec.clusters
                        if (trailKey != key) { trail.clear(); trailKey = key; model.trail = null }
                        if (pos != null) {
                            val last = trail.lastOrNull()
                            if (last != null && dist(last, pos) > TRAIL_JUMP) trail.clear()
                            if (trail.isEmpty() || dist(trail.last(), pos) >= TRAIL_STEP) {
                                trail.addLast(pos.copyOf())
                                var length = 0f
                                for (k in trail.size - 1 downTo 1) length += dist(trail[k], trail[k - 1])
                                while (trail.size > 2 && length > TRAIL_LENGTH) {
                                    length -= dist(trail[0], trail[1]); trail.removeFirst()
                                }
                                model.trail = trailPoints(trail)
                            }
                        }
                        val moved = pos != null && (lastPos == null || dist(lastPos, pos) > 0.01f)
                        model.body = snap.body; model.pos = pos; model.fwd = snap.fwd; model.flying = snap.flying
                        // Machinery shows with the room it is in, or once the player is on or beside it.
                        val movers = snap.movers.filter { m -> pos != null && (r.rooms.getOrElse(m.room) { false } ||
                            dist(pos, floatArrayOf(m.place[10], m.place[11], m.place[12])) < BESIDE) }
                        val moversChanged = model.movers.size != movers.size ||
                            movers.indices.any { model.movers[it].at != movers[it].at || !model.movers[it].place.contentEquals(movers[it].place) }
                        if (model.movers.size != movers.size) Log.i(TAG, "machinery: ${movers.size} parts of ${snap.movers.size}")
                        model.movers = movers
                        val markersChanged = model.markers != snap.markers
                        val counts = snap.markers.groupingBy { it.kind }.eachCount()
                        if (counts != lastMarkerCounts) {
                            Log.i(TAG, "markers: " + counts.entries.joinToString { "${it.value} ${it.key.name.lowercase()}" })
                            lastMarkerCounts = counts
                        }
                        model.markers = snap.markers
                        val waypointsChanged = model.waypoints.size != snap.waypoints.size ||
                            model.waypoints.indices.any { !model.waypoints[it].contentEquals(snap.waypoints[it]) }
                        if (waypointsChanged) {
                            model.waypoints = snap.waypoints
                            Log.i(TAG, "waypoints: " + snap.waypoints.joinToString("; ") { w -> w.joinToString { "%.1f".format(it) } })
                        }
                        if (rebuild || groundChanged || moved || moversChanged || markersChanged || waypointsChanged) { model.changed(); lastPos = pos?.copyOf() }
                        post(levelName(snap.map), areaName(snap.map, sec.ref.name),
                             if (pos == null) "No player right now" else "",
                             snap.objective ?: "", waypointDistance(pos, snap.waypoints),
                             snap.speed?.let { "${(it * METRES).roundToInt()} m/s" } ?: "",
                             model.under?.takeIf { pos != null && snap.flying }
                                 ?.let { "${max(0f, (pos!![2] - it) * METRES).roundToInt()} m" } ?: "", away = nowhere, craft = snap.vehicle)
                    }
                }
                saveDirty(force = false)
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                return
            } catch (e: RuntimeException) {
                Log.w(TAG, "map update failed", e)
                try { Thread.sleep(500) } catch (_: InterruptedException) { return }
            }
        } } finally {
            saveDirty(force = true)
        }
    }

    private fun post(l: String, a: String, s: String, o: String = "", d: String = "",
                     v: String = "", h: String = "", away: Boolean = false, craft: HaloVehicle? = null) {
        if (level.value == l && area.value == a && status.value == s &&
            objective.value == o && distance.value == d && speed.value == v && altitude.value == h &&
            idle.value == away && vehicle.value == craft) return
        main.post { level.value = l; area.value = a; status.value = s; objective.value = o; distance.value = d
                    speed.value = v; altitude.value = h; idle.value = away; vehicle.value = craft }
    }

    /** Room [c] is explored, and so is what lies open beneath it, seen from a tram or a bridge. */
    private fun enter(sec: HaloSection, r: Reveal, c: Int) {
        if (r.rooms[c] || sec.boundary[c]) return
        r.rooms[c] = true
        if (sec.roomDiagonal(c) < BIG_ROOM) revealRoomGround(sec, r, c)
        for (b in sec.below(c)) enter(sec, r, b)
    }

    private fun revealRoomGround(sec: HaloSection, r: Reveal, c: Int) {
        for (t in 0 until sec.tris) if (sec.anyRoom(sec.triCl[t]) { it == c }) for (k in 0..2) r.seen[sec.tri[3*t+k]] = true
    }

    /** The ground around [p]; whether any of it is new.  [flying]: all the way down (and up),
     *  but only what is outdoors, not the caves underneath. */
    private fun revealSight(sec: HaloSection, r: Reveal, p: FloatArray, flying: Boolean): Boolean {
        val v = sec.verts
        val out = if (flying) outdoorVerts(sec) else null
        var new = false
        for (i in 0 until v.size / 3) {
            if (r.seen[i]) continue
            val dx = v[3*i] - p[0]; val dy = v[3*i+1] - p[1]
            if (dx*dx + dy*dy > SIGHT * SIGHT) continue
            if (out != null) { if (!out[i]) continue }
            else { val dz = v[3*i+2] - p[2]; if (dx*dx + dy*dy + dz*dz * 4 > SIGHT * SIGHT) continue }   // height counts double
            r.seen[i] = true; new = true
        }
        return new
    }

    private var outdoorOf: HaloSection? = null
    private var outdoor = BooleanArray(0)

    /** The corners of faces in the section's huge rooms. */
    private fun outdoorVerts(sec: HaloSection): BooleanArray {
        if (outdoorOf !== sec) {
            val big = BooleanArray(sec.clusters) { !sec.boundary[it] && sec.roomDiagonal(it) >= BIG_ROOM }
            val on = BooleanArray(sec.verts.size / 3)
            for (t in 0 until sec.tris) if (sec.anyRoom(sec.triCl[t]) { big[it] }) for (k in 0..2) on[sec.tri[3*t+k]] = true
            outdoor = on; outdoorOf = sec
        }
        return outdoor
    }

    /** The edges and faces of what has been revealed; the Mac viewer's rebuild(). */
    private fun buildScene(sec: HaloSection, r: Reveal): HaloMapScene {
        val minAngle = if (sec.outdoor) 50 else 30
        fun hidden(m: Int) = m == HaloSection.WATER || m == HaloSection.INVISIBLE
        fun low(m: Int) = m == HaloSection.NATURAL || hidden(m)
        // A face shows once any room it borders has been visited; never if it only borders the outside.
        fun roomOn(rs: Int) = sec.anyRoom(rs) { !sec.boundary[it] && r.rooms[it] }
        fun out(rs: Int) = !sec.anyRoom(rs) { !sec.boundary[it] }
        val lines = IntList(); val walls = IntList(); val floors = IntList(); val depth = IntList()
        for (e in 0 until sec.edges) {
            if (sec.eang[e] < minAngle) continue
            val ua = sec.eup[2*e]; val ub = sec.eup[2*e+1]
            if (ua < CEILING && ub < CEILING) continue                        // cutaway: no ceilings
            val ma = sec.emat[2*e]; val mb = sec.emat[2*e+1]
            if (hidden(ma) && hidden(mb)) continue
            val a = sec.ecl[2*e]; val b = sec.ecl[2*e+1]
            if (out(a) && out(b)) continue
            val i0 = sec.eidx[2*e]; val i1 = sec.eidx[2*e+1]
            if (low(ma) && low(mb)) { if (r.seen[i0] && r.seen[i1]) lines.add(i0, i1) }
            else if (roomOn(a) || roomOn(b)) lines.add(i0, i1)
        }
        for (t in 0 until sec.tris) {
            val c = sec.triCl[t]; val up = sec.triUp[t]; val mk = sec.triMat[t]
            if (out(c) || up < CEILING || mk >= HaloSection.WATER) continue
            val k0 = sec.tri[3*t]; val k1 = sec.tri[3*t+1]; val k2 = sec.tri[3*t+2]
            val on = if (mk == HaloSection.NATURAL) r.seen[k0] && r.seen[k1] && r.seen[k2] else roomOn(c)
            if (!on) continue
            (if (up > FLOOR) floors else walls).add(k0, k1, k2)
            depth.add(k0, k1, k2)
        }
        return HaloMapScene(sec, lines.toArray(), walls.toArray(), floors.toArray(), depth.toArray())
    }

    private fun levelName(map: String?): String = map?.let { game.levels[it] ?: it } ?: ""

    /** The map fills the screen; Halo's HUD lettering lies over it. */
    @Composable
    override fun Content(corner: Dp, bottom: Dp) {
        val cyan = look.accent
        Box(Modifier.fillMaxSize().background(background)) {
            AndroidView(factory = { HaloMapView(it, model) }, modifier = Modifier.fillMaxSize())
            if (level.value.isNotEmpty()) {
                // The lettering stays readable over a busy map: one smooth shade behind it.
                Box(Modifier.fillMaxWidth().height(130.dp).background(Brush.verticalGradient(
                    0f to background.copy(alpha = 0.9f), 0.45f to background.copy(alpha = 0.6f), 1f to Color.Transparent)))
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp)) {
                    /* The level only: the section's name ("1", "Interior A") is
                     * Bungie's internal one and meant nothing to a player.  It is
                     * still tracked, for "clear this area". */
                    Text(level.value.uppercase(), style = text.copy(fontSize = 17.sp, color = cyan),
                         maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = corner))
                    // The waypoint is where the objective is: its distance goes on that line.
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                        Text(objective.value, style = text.copy(fontSize = 14.sp, letterSpacing = 0.5.sp, color = ink),
                             modifier = Modifier.weight(1f).alignByBaseline())
                        Distance(Modifier.padding(start = 12.dp).alignByBaseline())
                    }
                }
            }
            val v = vitals.value?.takeIf { level.value.isNotEmpty() }
            if (v != null) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(125.dp + bottom).background(
                Brush.verticalGradient(0f to Color.Transparent, 0.55f to background.copy(alpha = 0.6f), 1f to background.copy(alpha = 0.9f))))
            Column(Modifier.align(Alignment.BottomStart).padding(start = 20.dp, end = 20.dp, bottom = 16.dp + bottom)) {
                game.style.hud(v, vehicle.value, speed.value, altitude.value, text)
            }
            if (status.value.isNotEmpty()) {
                Text(status.value, style = text.copy(fontSize = 13.sp, color = cyan.copy(alpha = 0.8f)),
                     modifier = Modifier.align(Alignment.Center))
            }
            if (idle.value) HaloIdle(profile.value, game.levels.values.toList(), text, cyan, background, game.style.listWidth) { game.style.scene(it, disc) }
            if (askClear.value) ClearPrompt(cyan)
        }
    }

    @Composable
    private fun Distance(modifier: Modifier) {
        if (distance.value.isNotEmpty())
            Text("\u25C6 " + distance.value, style = text.copy(fontSize = 15.sp, color = Color(0xFFFF9466)), modifier = modifier)
    }

    /** Held finger on the map: clear what has been explored, here or everywhere. */
    @Composable
    private fun ClearPrompt(cyan: Color) {
        val dismiss = { askClear.value = false }
        Box(Modifier.fillMaxSize().background(Color(0xE004070D))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = dismiss),
            contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("CLEAR EXPLORED MAP", style = text.copy(fontSize = 15.sp, color = cyan))
                Spacer(Modifier.height(14.dp))
                @Composable fun choice(label: String, act: () -> Unit) {
                    val shape = RoundedCornerShape(4.dp)
                    Box(Modifier.padding(vertical = 5.dp).width(220.dp).clip(shape)
                            .border(BorderStroke(1.dp, cyan.copy(alpha = 0.6f)), shape)
                            .background(cyan.copy(alpha = 0.08f))
                            .clickable { act(); dismiss() }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center) {
                        Text(label, style = text.copy(fontSize = 13.sp, color = cyan))
                    }
                }
                if (area.value.isNotEmpty()) choice("THIS AREA") { clearRequest = CLEAR_AREA }
                choice("ALL OF ${game.name.uppercase()}") { clearRequest = CLEAR_ALL }
                choice("CANCEL") {}
            }
        }
    }

    private class IntList {
        private var a = IntArray(1024); var size = 0; private set
        fun add(vararg v: Int) {
            if (size + v.size > a.size) a = a.copyOf(maxOf(a.size * 2, size + v.size))
            for (x in v) a[size++] = x
        }
        fun toArray(): IntArray = a.copyOf(size)
    }

    companion object {
        /** The companion for a game, by its key; null if it is neither Halo. */
        fun forGame(context: Context, gameKey: String, disc: String): GameCompanion? =
            GAMES[gameKey]?.let { HaloCompanion(context, it, disc) }

        private const val TAG = "halo-map"
        /** World units from the player to a machine's middle. */
        private const val BESIDE = 8f
        private const val CEILING = -70; private const val FLOOR = 70   // face normal z x100
        private const val BIG_ROOM = 150f                 // rooms larger than this reveal by sight
        private const val SIGHT = 30f
        private const val METRES = 3.048f                // per world unit, as Halo's HUD counts
        private const val EYE = 0.62f                     // the player's eyes above their feet
        private const val SAVE_EVERY_MS = 3000L
        private const val CLEAR_AREA = 1; private const val CLEAR_ALL = 2

        private val HUD = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium,
                                    letterSpacing = 2.sp)
        /** The blue of Halo's own HUD and menus. */
        private val BLUE = Color(0xFF62A8F8)
        private val INK = Color(0xFFDCEFF7)
        /** HaloMapView clears to the same. */
        private val BACKGROUND = Color(0xFF04070D)
        private val HALO = HaloStyle(PanelLook(BACKGROUND, BLUE, INK, HUD, caps = true),
            HaloMapColours(floatArrayOf(0.31f, 0.85f, 1f), floatArrayOf(0.11f, 0.44f, 0.60f), floatArrayOf(0.016f, 0.027f, 0.051f)),
            { centred, _ -> HaloRing(centred) },
            { v, craft, speed, height, text -> HaloHud(v, craft, speed, height, text) })
        /** Halo 2's: a stronger blue than Halo's cyan, on navy, and its wide lettering. */
        private val HALO2 = HaloStyle(PanelLook(Color(0xFF030A18), Color(0xFF5AA9FF), Color(0xFFCFE6FF),
            HUD.copy(letterSpacing = 1.2.sp, textGeometricTransform = TextGeometricTransform(scaleX = 1.12f)), caps = true),
            HaloMapColours(floatArrayOf(0.30f, 0.64f, 1f), floatArrayOf(0.07f, 0.32f, 0.72f), floatArrayOf(0.012f, 0.039f, 0.094f)),
            { centred, disc -> Halo2Scene(centred, disc) },
            { v, craft, speed, height, text -> Halo2Hud(v, craft, speed, height, text) }, listWidth = 0.41f)

        private fun dist(a: FloatArray, b: FloatArray): Float {
            val dx = a[0] - b[0]; val dy = a[1] - b[1]; val dz = a[2] - b[2]
            return sqrt(dx*dx + dy*dy + dz*dz)
        }

        /** To the nearest waypoint from the player's eyes, in whole metres; "" with none. */
        private fun waypointDistance(pos: FloatArray?, waypoints: List<FloatArray>): String {
            if (pos == null || waypoints.isEmpty()) return ""
            val eye = floatArrayOf(pos[0], pos[1], pos[2] + EYE)
            return "${(waypoints.minOf { dist(eye, it) } * METRES).roundToInt()} m"
        }

        private val LEVELS = mapOf(
            "a10" to "The Pillar of Autumn", "a30" to "Halo", "a50" to "The Truth and Reconciliation",
            "b30" to "The Silent Cartographer", "b40" to "Assault on the Control Room",
            "c10" to "343 Guilty Spark", "c20" to "The Library", "c40" to "Two Betrayals",
            "d20" to "Keyes", "d40" to "The Maw",
        )

        private val GAMES = mapOf(
            "t4d530004" to HaloGame("Halo", "halo", LEVELS, HALO) { HaloLive() },
            "t4d530064" to HaloGame("Halo 2", "halo2", Halo2Level.NAMES, HALO2) { Halo2Live() },
        )

        /** Trail: a point every this much movement (world units, ~3 m each), */
        const val TRAIL_STEP = 0.5f
        /** this much path kept (about 75 m: the current room and the last), */
        const val TRAIL_LENGTH = 25f
        /** and a jump this big (a respawn, a cutscene) starts it afresh. */
        const val TRAIL_JUMP = 10f

        /** x, y, z, opacity per point, oldest first, ending at the player; the
         *  opacity rises from 0 at the far end, slowly at first. */
        fun trailPoints(trail: List<FloatArray>): FloatArray {
            val n = trail.size
            val out = FloatArray(n * 4)
            for (i in 0 until n) {
                val p = trail[i]
                val t = if (n > 1) i / (n - 1).toFloat() else 1f
                out[i * 4] = p[0]; out[i * 4 + 1] = p[1]; out[i * 4 + 2] = p[2] + 0.05f
                out[i * 4 + 3] = t * t
            }
            return out
        }

        /** "c10_interiora" -> "Interior A"; other names lose the level prefix. */
        fun areaName(map: String?, section: String): String {
            val s = if (map != null) section.removePrefix(map).trimStart('_') else section
            val m = Regex("^(interior|exterior)([a-z])$").find(s)
            return if (m != null) "${m.groupValues[1].replaceFirstChar { it.uppercase() }} ${m.groupValues[2].uppercase()}"
                   else s.replace('_', ' ')
        }
    }
}
