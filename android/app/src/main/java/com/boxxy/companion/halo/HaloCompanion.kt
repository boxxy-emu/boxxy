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
 * What has been revealed is kept per section, and between sessions ([RevealStore]); the
 * level's other sections show around the loaded one, fainter ([HaloElsewhere]).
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
    /** A clear asked for from the UI, done on the map thread: [CLEAR_LEVEL] or [CLEAR_ALL]. */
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
        /* The level's other sections, where explored. */
        var around: HaloElsewhere? = null
        var lastPos: FloatArray? = null
        var lastMarkerCounts: Map<HaloMarkerKind, Int>? = null
        /* The trail: positions every TRAIL_STEP of movement, at most
         * TRAIL_LENGTH of path, cleared on a new level or a jump. */
        val trail = ArrayDeque<FloatArray>()
        var trailKey: String? = null
        /* Where the player last was: the level, its section, the place. */
        var wasMap: String? = null; var wasIn = -1; var was: FloatArray? = null
        var key: String? = null
        var lastVitals: HaloVitals? = null
        var known = profileStore.load()
        main.post { profile.value = known }
        var profileAt = 0L
        try { while (running) {
            try {
                when (clearRequest) {
                    CLEAR_LEVEL -> key?.substringBefore('/')?.let { m ->
                        reveals.keys.removeAll { it.startsWith("$m/") }; store.deleteLevel(m); around = null }
                    CLEAR_ALL -> { reveals.clear(); store.deleteAll(); around = null }
                }
                if (clearRequest != 0) { clearRequest = 0; model.scene = null; lastPos = null }
                val snap = live.tick()
                val v = snap?.vitals
                if (v != lastVitals) { lastVitals = v; main.post { vitals.value = v } }
                if (snap != null && System.currentTimeMillis() - profileAt > 1000) {
                    profileAt = System.currentTimeMillis()
                    val p = live.profile()
                    if (p != null && p != known) {
                        known = p
                        /* What is kept is shown at the next start, until the game has read
                         * the profile itself.  An older save state's goes back in time, and
                         * that start has the newest in-game save again: not that one. */
                        val kept = profileStore.load()
                        if (loadedAt == 0L || kept == null || !kept.ahead(p)) profileStore.save(p)
                        main.post { profile.value = p }
                        Log.i(TAG, "profile: ${p.done.count { it }} levels finished, last ${p.last}")
                    }
                }
                if (snap == null) {
                    post("", "", "", away = true)
                } else {
                    val ref = snap.section
                    if (ref != null && snap.pos != null && snap.map != null) {
                        val p = was
                        if (snap.map != wasMap) { if (wasMap != null && System.currentTimeMillis() - loadedAt > LOAD_MS) entry = null }
                        else if (ref.index != wasIn && p != null) { crossed(live, snap.map, wasIn, ref.index, p, snap.pos); exitsChanged = true }
                        wasMap = snap.map; wasIn = ref.index; was = snap.pos
                    }
                    if (ref != null && (section == null || section.ref != ref)) {
                        val t0 = System.nanoTime()
                        section = live.load(ref)
                        Log.i(TAG, "section ${snap.map}/${ref.name}: " + (section?.let {
                            "${it.tris} faces, ${it.edges} edges, ${it.clusters} rooms" } ?: "did not parse") +
                            " in ${(System.nanoTime() - t0) / 1_000_000} ms")
                        // Within a level, what was shown stays until the new section is ready.
                        if (model.scene?.map != snap.map) model.scene = null
                        if (model.scene == null) model.ground = null
                        model.under = null; model.movers = emptyList(); model.exits = emptyList()
                        lastPos = null
                        saveDirty(force = true)          // what follows reads it back
                        val t1 = System.nanoTime()
                        around = section?.takeIf { it.tris > 0 && snap.map != null && snap.map != "ui" }
                            ?.let { elsewhere(snap.map!!, "${snap.map}/${ref.name}", it) }
                        val t2 = System.nanoTime()
                        floors = section?.let { HaloFloors(it, around) }
                        Log.i(TAG, "${around?.faces ?: 0} faces around it in ${(t2 - t1) / 1_000_000} ms, " +
                              "floors in ${(System.nanoTime() - t2) / 1_000_000} ms")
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
                        if (exitsChanged) { exitsChanged = false; rebuild = true }
                        if (rebuild) {
                            val t3 = System.nanoTime()
                            val shown = sec.drawable(r.seen) { r.rooms[it] }
                            model.exits = exits(live, ref!!, snap.map!!, sec, shown)
                            model.scene = buildScene(snap.map, sec, shown, around)
                            Log.i(TAG, "rooms ${r.rooms.count { it }} revealed (in ${snap.cluster}) at " +
                                  pos?.joinToString { "%.1f".format(it) } + ": " +
                                  "${model.scene!!.lines.size / 2} edges, ${model.scene!!.depth.size / 3} faces, " +
                                  "${(model.scene!!.beyond?.lines?.size ?: 0) / 2} edges around in ${(System.nanoTime() - t3) / 1_000_000} ms")
                        }
                        // The player nowhere in this section, and none of it explored: a cutscene, or loading.
                        val nowhere = r.rooms.none { it } && snap.cluster !in 0 until sec.clusters
                        if (trailKey != snap.map) { trail.clear(); trailKey = snap.map; model.trail = null }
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

    /** The edges and faces of what has been revealed, and of what was in the level's other sections. */
    private fun buildScene(map: String?, sec: HaloSection, shown: Explored, around: HaloElsewhere?): HaloMapScene {
        val lines = IntList(); val walls = IntList(); val floors = IntList(); val depth = IntList()
        for (e in shown.edges) lines.add(sec.eidx[2*e], sec.eidx[2*e+1])
        for (t in shown.faces) {
            val k0 = sec.tri[3*t]; val k1 = sec.tri[3*t+1]; val k2 = sec.tri[3*t+2]
            (if (sec.triUp[t] > FLOOR) floors else walls).add(k0, k1, k2)
            depth.add(k0, k1, k2)
        }
        val beyond = around?.lists(shown, sec.edges, sec.tris, sec.verts.size / 3)
        if (beyond != null) { depth.add(*beyond.walls); depth.add(*beyond.floors) }
        return HaloMapScene(map, sec, around, beyond, lines.toArray(), walls.toArray(), floors.toArray(), depth.toArray())
    }

    /** The shapes of level [shapesOf]'s other sections, by [RevealStore.names]. */
    private val shapes = HashMap<String, HaloSection>()
    private var shapesOf: String? = null

    /** What is explored of [map]'s sections other than [key], the loaded one; null if nothing. */
    private fun elsewhere(map: String, key: String, sec: HaloSection): HaloElsewhere? {
        if (shapesOf != map) { shapes.clear(); shapesOf = map }
        if (!store.hasShape(key, sec)) store.saveShape(key, sec)
        val others = ArrayList<Pair<HaloSection, Explored>>()
        for (name in store.names(map)) if (name != store.safe(key)) {
            val s = shapes[name] ?: store.loadShape(name)?.also { shapes[name] = it } ?: continue
            val r = store.load(name, s.clusters, s.verts.size / 3) ?: continue
            others += s to s.drawable(r.seen) { r.rooms[it] }
        }
        return if (others.isEmpty()) null else HaloElsewhere(sec, others)
    }

    /** Section [to] of level [map], entered from [from] near [at]. */
    private class Entry(val map: String, val from: Int, val to: Int, val at: FloatArray)
    /** How the player came into the section they are in; null if not known. */
    @Volatile private var entry: Entry? = null
    /** As it was before the last load of a state, for when that is undone. */
    private var entryBefore: Entry? = null
    /** When a state was last loaded: a section change then is no walk. */
    @Volatile private var loadedAt = 0L
    @Volatile private var exitsChanged = false

    override fun stateSaved(name: String) {
        val f = entryFile(name); val e = entry
        try {
            if (e == null) { f.delete(); return }
            f.parentFile?.mkdirs()
            f.writeText("${e.map} ${e.from} ${e.to} ${e.at.joinToString(" ")}")
        } catch (x: java.io.IOException) { Log.w(TAG, "the way in was not saved with $name", x) }
    }

    override fun stateLoaded(name: String) {
        entryBefore = entry
        setEntry(try {
            val w = entryFile(name).takeIf { it.isFile }?.readText()?.trim()?.split(' ')
            if (w?.size == 6) Entry(w[0], w[1].toInt(), w[2].toInt(), FloatArray(3) { w[3 + it].toFloat() }) else null
        } catch (x: java.io.IOException) { null } catch (x: NumberFormatException) { null })
    }

    override fun loadUndone() { val e = entry; setEntry(entryBefore); entryBefore = e }

    private fun setEntry(e: Entry?) {
        loadedAt = System.currentTimeMillis(); entry = e; exitsChanged = true
    }

    private fun entryFile(name: String) = java.io.File(context.filesDir, "companion/${game.folder}_entry/${store.safe(name)}")

    /** The player is in another section of [map] than before: by which way, if they walked. */
    private fun crossed(live: HaloSource, map: String, from: Int, to: Int, was: FloatArray, pos: FloatArray) {
        if (System.currentTimeMillis() - loadedAt < LOAD_MS) return
        val near = live.joins.any { it.from == from && it.to == to && dist(it.past, pos) < AT_JOIN }
        entry = if (near && dist(was, pos) < AT_JOIN) Entry(map, from, to, pos.copyOf()) else null
    }

    /**
     * The ways out of the loaded section, where explored, the one the player
     * came in by told apart.  Having been where one leads is no reason to leave it
     * out -- both games send the player back through places they know.
     */
    private fun exits(live: HaloSource, loaded: HaloSectionRef, map: String, sec: HaloSection, shown: Explored): List<HaloExit> {
        val out = live.joins.filter { it.from == loaded.index }
        val back = entry?.takeIf { it.map == map && it.to == loaded.index }
            ?.let { e -> out.filter { it.to == e.from }.minByOrNull { dist(it.at, e.at) }?.takeIf { dist(it.at, e.at) < AT_JOIN } }
        return out.mapNotNull { j ->
            sec.floorOf(shown.faces, j.at, DEEP)?.let { HaloExit(floatArrayOf(j.at[0], j.at[1], it), j.way, j === back) }
        }.also { l -> Log.i(TAG, "ways out: " + l.joinToString("; ") { e -> e.at.joinToString(" ") { "%.0f".format(it) } + if (e.cameBy) " (came by)" else "" }) }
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

    /** Held finger on the map: clear what has been explored, in this level or everywhere. */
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
                if (area.value.isNotEmpty()) choice("THIS LEVEL") { clearRequest = CLEAR_LEVEL }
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
        /** How far below the middle of a trigger its floor may be. */
        private const val DEEP = 6f
        /** How near a join, in world units, a change of section is through it: lifts are 25 wide. */
        private const val AT_JOIN = 25f
        private const val LOAD_MS = 3000L
        /** World units from the player to a machine's middle. */
        private const val BESIDE = 8f
        private const val FLOOR = 70   // face normal z x100
        private const val BIG_ROOM = 150f                 // rooms larger than this reveal by sight
        private const val SIGHT = 30f
        private const val METRES = 3.048f                // per world unit, as Halo's HUD counts
        private const val EYE = 0.62f                     // the player's eyes above their feet
        private const val SAVE_EVERY_MS = 3000L
        private const val CLEAR_LEVEL = 1; private const val CLEAR_ALL = 2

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
