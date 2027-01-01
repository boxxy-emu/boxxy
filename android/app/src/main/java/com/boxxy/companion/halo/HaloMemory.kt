package com.boxxy.companion.halo

import com.boxxy.companion.GuestRam
import com.boxxy.companion.GuestRam.phys
import com.boxxy.companion.GuestRam.u16
import com.boxxy.companion.GuestRam.u32
import java.nio.ByteBuffer
import kotlin.math.acos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Halo: Combat Evolved (Xbox, Rev 2 USA) in guest memory.  Verified on the Thor
 * 2026-12-15 (tools/halo-map/live.py has the same reads, for the Mac viewer):
 *
 *  - Tag index at 0x3A6000: (tag array, scenario tag id, -, tag count).  Tag
 *    entries are 32 bytes: class (reversed) at +0, id at +0xC, name at +0x10,
 *    data at +0x14.  The scenario tag's name gives the level (levels\c10\c10).
 *  - The scenario's structure BSPs (sections): reflexive at scenario +0x5A4,
 *    32-byte entries -- file offset, size, load address, -, ..., sbsp tag id at
 *    +28.  A section's whole BSP block sits in RAM at its load address while it
 *    is the loaded one, and the loaded one is the only sbsp tag entry with a
 *    data pointer.  (Comparing RAM with the BSPs does not work: blocks from
 *    earlier loads stay behind.)
 *  - Data arrays carry '@t@d' at +0x28 and their data at +0x34.  "players":
 *    212-byte datums, the player's unit handle at +0x34.  "object": 12-byte
 *    entries, the object at +8.  Object +0x0C position, +0x24 facing, +0x30
 *    up, +0x4C (u16) the cluster -- the room -- it is in, +0xCC the object it
 *    is attached to: the vehicle a unit rides in.  An attached object's
 *    position and facing are relative to that one, and its cluster is 0xFFFF.
 *
 * The BSP layout (collision BSP at sbsp +0xB0, structure leaves +0xE0,
 * materials +0xA4, portals +0x154) is the one tools/halo-map/bsp.py reads from
 * the disc; see the companion-map project notes.
 */

/** One section of the scenario: its BSP block's size and load address, and its sbsp tag. */
data class HaloSectionRef(val index: Int, val name: String, val loadAddress: Long, val size: Int,
                          val tagEntry: Long)

data class HaloSnapshot(
    val map: String?,
    val section: HaloSectionRef?,
    /** The room (cluster) the player is in, or -1. */
    val cluster: Int,
    val pos: FloatArray?,
    val fwd: FloatArray?,
    /** In a vehicle that flies.  ([pos], [fwd] and [cluster] are those of any vehicle the player is in.) */
    val flying: Boolean = false,
    /** How fast the vehicle the player is in moves, world units a second; null on foot. */
    val speed: Float? = null,
    /** That vehicle; null on foot. */
    val vehicle: HaloVehicle? = null,
    /** Other things around the player worth showing (see [HaloLive.markers]). */
    val markers: List<HaloMarker> = emptyList(),
    /** The game's own waypoints on screen now: world positions. */
    val waypoints: List<FloatArray> = emptyList(),
    /** The mission objective, as the pause screen has it, or null. */
    val objective: String? = null,
    /** Where [pos] and [fwd] were read. */
    val body: HaloBody? = null,
    /** The player's own state, null when there is no living player. */
    val vitals: HaloVitals? = null,
    /** The moving parts of the level around the player. */
    val movers: List<HaloMover> = emptyList(),
)

/**
 * [len] bytes of the running game's own program or data at [va], within one
 * page: it is not at a fixed physical address, so by the page tables.
 */
internal fun readProgram(va: Long, len: Int): ByteBuffer? {
    if ((va and 0xFFF) + len > 0x1000) return null
    val pde = GuestRam.read(PAGE_DIRECTORY + (va shr 22) * 4, 4)?.let { u32(it, 0) } ?: return null
    if (pde and 0x81L != 1L) return null                        // there, and not one large page
    val pte = GuestRam.read((pde and 0xFFFFF000L) + ((va shr 12) and 1023) * 4, 4)?.let { u32(it, 0) } ?: return null
    if (pte and 1L == 0L) return null
    return GuestRam.read((pte and 0xFFFFF000L) + (va and 0xFFF), len)
}

private const val PAGE_DIRECTORY = 0xF000L

/** What Halo's HUD says about the player. */
data class HaloVitals(
    /** 1 is full; an overshield goes up to 3. */
    val shield: Float,
    val health: Float,
    val frags: Int,
    val plasmas: Int,
    /** The kind thrown next is the plasma grenade. */
    val plasmaNext: Boolean,
    /** Null with none in hand: driving, say. */
    val weapon: HaloWeapon?,
    /** The one in the left hand, with two. */
    val second: HaloWeapon? = null,
)

/** [name] by its tag ("banshee"); [health] 1 when undamaged. */
data class HaloVehicle(val name: String, val health: Float)

/** [loaded] and [reserve] rounds, of [size] a magazine, or for one that runs on a charge, [battery] (percent). */
data class HaloWeapon(val name: String, val loaded: Int, val reserve: Int, val size: Int, val battery: Int?,
                      /** 0 cool, 1 overheated. */ val heat: Float)

/** An object in guest RAM: its address, whether it is a vehicle, and where in it
 *  its position, facing and up are. */
class HaloBody(val addr: Long, val vehicle: Boolean, val posAt: Int = 0x0C, val fwdAt: Int = 0x24, val upAt: Int = 0x30) {
    /** Which way it faces, from the start of the object. */
    fun heading(o: ByteBuffer): FloatArray {
        val f = FloatArray(3) { o.getFloat(fwdAt + 4 * it) }
        if (vehicle) {
            /* The way it is headed, also with the nose straight up or down,
             * where the facing has no direction on the map but the roof does. */
            val z = f[2]
            f[0] -= z * o.getFloat(upAt); f[1] -= z * o.getFloat(upAt + 4)
        }
        return f
    }
    /** How much of the object that takes. */
    val size get() = maxOf(posAt, fwdAt, upAt) + 12
}

/**
 * Where the game swaps section [from] for [to] (numbers in the level's list):
 * [past], the middle of the trigger box, where the player is once it has.  A
 * join has one trigger for each way, a few steps apart: [at] is between the
 * two (at the trigger itself if they are far apart), and [way] from the other to this; null if it has no other.
 */
class HaloJoin(val from: Int, val to: Int, val at: FloatArray, val past: FloatArray, val way: FloatArray?) {
    companion object {
        /** From the triggers' sections (two to each) and boxes: a corner, forward, up, and the
         *  size along forward, left and up. */
        fun of(ends: List<IntArray>, boxes: List<FloatArray>): List<HaloJoin> {
            val mid = boxes.map { b ->
                val f = b.copyOfRange(3, 6); val u = b.copyOfRange(6, 9)
                val l = floatArrayOf(u[1]*f[2] - u[2]*f[1], u[2]*f[0] - u[0]*f[2], u[0]*f[1] - u[1]*f[0])
                FloatArray(3) { b[it] + (f[it] * b[9] + l[it] * b[10] + u[it] * b[11]) / 2 }
            }
            fun far(a: FloatArray, b: FloatArray) = (0..2).sumOf { ((a[it] - b[it]) * (a[it] - b[it])).toDouble() }
            return ends.indices.filter { i -> mid[i].all { it.isFinite() && it < 1e5f && it > -1e5f } }.map { i ->
                val back = ends.indices.filter { ends[it][0] == ends[i][1] && ends[it][1] == ends[i][0] }
                    .minByOrNull { far(mid[it], mid[i]) }?.takeIf { far(mid[it], mid[i]) < FAR * FAR }
                if (back == null) HaloJoin(ends[i][0], ends[i][1], mid[i], mid[i], null)
                else HaloJoin(ends[i][0], ends[i][1],
                              if (far(mid[i], mid[back]) < NEAR * NEAR) FloatArray(3) { (mid[i][it] + mid[back][it]) / 2 } else mid[i], mid[i],
                              FloatArray(3) { mid[i][it] - mid[back][it] })
            }
        }
        /** World units: further apart, two triggers are not of the same join. */
        private const val FAR = 40.0
        /** And between two this close, the join is half way; else at the trigger itself. */
        private const val NEAR = 15.0
    }
}

/** A Halo game's state, read from guest RAM on the companion's thread. */
internal interface HaloSource {
    /** Now; null with no level loaded. */
    fun tick(): HaloSnapshot?
    /** The section's geometry, built from what is in RAM; null if it does not parse. */
    fun load(ref: HaloSectionRef): HaloSection?
    /** The level's sections, and where one leads into another. */
    val sections: List<HaloSectionRef>
    val joins: List<HaloJoin>
    /** The player profile in use, or null. */
    fun profile(): HaloProfile?
}

enum class HaloMarkerKind { ENEMY, ALLY, NEUTRAL, VEHICLE, WEAPON, HEALTH }

data class HaloMarker(val kind: HaloMarkerKind, val x: Float, val y: Float, val z: Float)

internal class HaloLive : HaloSource {
    override fun load(ref: HaloSectionRef) = HaloSection.load(this, ref)

    private var key: Pair<Long, Int>? = null
    private var tagsAt = 0L
    private var tagArray = 0L
    private var scnrData = 0L
    var map: String? = null; private set
    override var sections: List<HaloSectionRef> = emptyList(); private set
    override var joins: List<HaloJoin> = emptyList(); private set
    private var obj = -1L
    private var objAt = 0L
    /** The player's object handle, to leave out of [markers]. */
    private var playerHandle = -1L

    /** The tag name of [tagId], from the tag index. */
    fun tagName(tagId: Long): String? {
        val e = GuestRam.read(phys(tagArray) + (tagId and 0xFFFF) * 32, 32) ?: return null
        return GuestRam.cstr(phys(u32(e, 16)))
    }

    /** The level's tables, kept for a while: read again every [TAGS_MS], and at
     *  once if no section matched ([tick]).  A save state is loaded while this
     *  runs, and tables read halfway through one are wrong with the right [key]. */
    private fun loadTags(now: Long): Boolean {
        val hdr = GuestRam.read(TAG_INDEX, 16) ?: return false
        val arr = u32(hdr, 0); val scnr = u32(hdr, 4); val count = hdr.getInt(12)
        if (count <= 0 || count > 20000) return false
        val same = key == scnr to count
        if (same && now - tagsAt < TAGS_MS) return true
        tagArray = arr; weaponTag = -1L
        val scnrEntry = GuestRam.read(phys(arr) + (scnr and 0xFFFF) * 32, 32) ?: return false
        if (u32(scnrEntry, 12) != scnr) return false
        map = GuestRam.cstr(phys(u32(scnrEntry, 16)))?.substringAfterLast('\\')
        scnrData = phys(u32(scnrEntry, 20))
        val refl = GuestRam.read(scnrData + 0x5A4, 12) ?: return false
        val n = refl.getInt(0)
        if (n !in 0..64) return false
        val list = GuestRam.read(phys(u32(refl, 4)), n * 32) ?: return false
        sections = (0 until n).map { i ->
            val tid = u32(list, i * 32 + 28)
            HaloSectionRef(i, tagName(tid)?.substringAfterLast('\\') ?: "section $i",
                           u32(list, i * 32 + 8), list.getInt(i * 32 + 4),
                           phys(arr) + (tid and 0xFFFF) * 32)
        }
        joins = joins(n)
        key = scnr to count; tagsAt = now
        if (!same) obj = -1L
        return true
    }

    /** The scenario's section switches (+0x39C, 8 bytes: trigger volume, from, to), and their
     *  volumes (+0x360, 96 bytes: forward at 48, up, a corner, the size). */
    private fun joins(sections: Int): List<HaloJoin> {
        val s = GuestRam.read(scnrData + 0x39C, 8) ?: return emptyList()
        val v = GuestRam.read(scnrData + 0x360, 8) ?: return emptyList()
        val n = s.getInt(0); val volumes = v.getInt(0)
        if (n !in 1..256 || volumes !in 1..4096) return emptyList()
        val list = GuestRam.read(phys(u32(s, 4)), n * 8) ?: return emptyList()
        val ends = ArrayList<IntArray>(); val boxes = ArrayList<FloatArray>()
        for (i in 0 until n) {
            val at = list.getShort(i * 8).toInt(); val from = list.getShort(i * 8 + 2).toInt(); val to = list.getShort(i * 8 + 4).toInt()
            if (at !in 0 until volumes || from !in 0 until sections || to !in 0 until sections || from == to) continue
            val b = GuestRam.read(phys(u32(v, 4)) + at * 96 + 48, 48) ?: continue
            ends += intArrayOf(from, to)
            boxes += FloatArray(12) { k -> b.getFloat(4 * (if (k < 3) k + 6 else if (k < 9) k - 3 else k)) }
        }
        return HaloJoin.of(ends, boxes)
    }

    /**
     * The first player's waypoints ("nav points"), from the game's table (4
     * per player, 12 bytes each; found on the Thor, 2026-12-26): the icon type
     * (s16, -1 none) at 0, what it is tied to in the low 4 bits at 2 (0 a
     * cutscene flag, 1 an object), height above that at 4, the flag's index or
     * the object's handle at 8.  Flags are the scenario's: 92 bytes each, the
     * position at 0x24.
     */
    private fun waypoints(): List<FloatArray> {
        val t = GuestRam.read(NAV_POINTS, 4 * 12) ?: return emptyList()
        val out = ArrayList<FloatArray>()
        for (i in 0 until 4) {
            if (t.getShort(i * 12).toInt() == -1) continue
            val up = t.getFloat(i * 12 + 4)
            val at = u32(t, i * 12 + 8)
            val p = when (u16(t, i * 12 + 2) and 0xF) {
                0 -> flagPosition(at)
                1 -> objectPosition(at)
                else -> null                                     // multiplayer goals
            } ?: continue
            p[2] += up
            if (p.all { it.isFinite() && it < 1e5f && it > -1e5f }) out += p
        }
        return out
    }

    private fun flagPosition(index: Long): FloatArray? {
        val refl = GuestRam.read(scnrData + 0x4E4, 8) ?: return null
        if (index >= u32(refl, 0).coerceAtMost(4096)) return null
        val p = GuestRam.read(phys(u32(refl, 4)) + index * 92 + 0x24, 12) ?: return null
        return FloatArray(3) { p.getFloat(it * 4) }
    }

    /** What [o] (the start of an object) is attached to, or itself, with the
     *  handle (NONE for itself) and address; null if that is gone. */
    private fun root(o: ByteBuffer, addr: Long): Triple<ByteBuffer, Long, Long>? {
        var at = o; var handle = NONE; var from = addr
        val oh by lazy { GuestRam.read(OBJECT_HDR, 0x38) }
        repeat(4) {                                      // a gunner on a vehicle on a dropship
            val up = u32(at, ATTACHED)
            if (up == NONE) return Triple(at, handle, from)
            val i = up and 0xFFFF
            if (i >= u16(oh ?: return null, 0x20)) return null
            val e = GuestRam.read(phys(u32(oh!!, 0x34)) + i * 12, 12) ?: return null
            if (u16(e, 0).toLong() != up shr 16) return null
            from = phys(u32(e, 8))
            at = GuestRam.read(from, HEAD) ?: return null
            handle = up
        }
        return null
    }

    private fun objectPosition(handle: Long): FloatArray? {
        val oh = GuestRam.read(OBJECT_HDR, 0x38) ?: return null
        val i = handle and 0xFFFF
        if (i >= u16(oh, 0x20)) return null
        val e = GuestRam.read(phys(u32(oh, 0x34)) + i * 12, 12) ?: return null
        if (u16(e, 0).toLong() != handle shr 16) return null       // gone, its slot reused
        val addr = phys(u32(e, 8))
        val o = root(GuestRam.read(addr, HEAD) ?: return null, addr)?.first ?: return null
        return FloatArray(3) { o.getFloat(0x0C + it * 4) }
    }

    /**
     * The current objective: the game keeps a pointer to a message in the
     * level's HUD message tag (scenario +0x5A0).  The tag: text size at 0 and
     * address at 0xC; elements (2 bytes: type, length) at 0x14; messages (64
     * bytes: name, u16 text start at 0x20, u16 first element at 0x22) at 0x20.
     * Text is UTF-16, "|n" a line break.  Null unless the pointer is to one of
     * this level's messages.
     */
    private fun objective(): String? {
        val msg = GuestRam.read(OBJECTIVE, 4)?.let { u32(it, 0) } ?: return null
        if (msg == 0L) return null
        val tagId = GuestRam.read(scnrData + 0x5A0, 4)?.let { u32(it, 0) } ?: return null
        if (tagId == 0xFFFFFFFFL) return null
        val entry = GuestRam.read(phys(tagArray) + (tagId and 0xFFFF) * 32, 32) ?: return null
        if (u32(entry, 12) != tagId) return null
        val tag = GuestRam.read(phys(u32(entry, 20)), 0x2C) ?: return null
        val off = msg - u32(tag, 0x24)
        if (off < 0 || off % 64 != 0L || off / 64 >= u32(tag, 0x20)) return null
        val m = GuestRam.read(phys(msg) + 0x20, 2) ?: return null
        val start = u16(m, 0) * 2L; val size = u32(tag, 0)
        if (start >= size) return null
        val len = (size - start).coerceAtMost(512).toInt()
        val text = GuestRam.read(phys(u32(tag, 0x0C)) + start, len) ?: return null
        val sb = StringBuilder()
        for (k in 0 until len / 2) { val c = text.getChar(k * 2); if (c == '\u0000') break; sb.append(c) }
        return sb.toString().replace("|n", " ").replace(Regex("\\s+"), " ")
            .trim().trimStart('\u00BB', '>').trim().ifEmpty { null }
    }

    private fun findObject(): Long {
        val ph = GuestRam.read(PLAYERS_HDR, 0x38) ?: return -1
        val oh = GuestRam.read(OBJECT_HDR, 0x38) ?: return -1
        if (!named(ph, "players") || !named(oh, "object")) return -1
        val datum = GuestRam.read(phys(u32(ph, 0x34)), 0x38) ?: return -1
        val handle = u32(datum, 0x34)
        if (handle == 0xFFFFFFFFL) return -1                 // no unit: dead, or a cutscene
        val entry = GuestRam.read(phys(u32(oh, 0x34)) + (handle and 0xFFFF) * 12, 12) ?: return -1
        playerHandle = handle
        return phys(u32(entry, 8))
    }

    /**
     * Live units, vehicles and pickups near the player, from the object table
     * (found on the Thor, 2026-12-25).  Each 12-byte entry: salt u16 at 0,
     * the object type in byte 3 (0 biped, 1 vehicle, 2 weapon, 3 equipment,
     * ...), the object at 8.  In the object: its tag at 0, position at 0x0C,
     * a weapon's owner at 0x74 (kept after the owner dies), the object it is
     * attached to at 0xCC (a passenger's vehicle), body health at 0x90 (dead units at or below 0; the Monitor
     * 1.0), shields at 0x94, and a unit's team at 0x68 (see [unitKind]).
     * [myVehicle]: the vehicle the player is in, if any, left out too.
     */
    private fun markers(me: FloatArray, myVehicle: Long): List<HaloMarker> {
        val oh = GuestRam.read(OBJECT_HDR, 0x38) ?: return emptyList()
        val max = u16(oh, 0x20).coerceAtMost(4096)
        val table = GuestRam.read(phys(u32(oh, 0x34)), max * 12) ?: return emptyList()
        val out = ArrayList<HaloMarker>()
        /* A unit's weapon stays parented to its body after it dies, and can
         * be picked up there: such a weapon counts as lying on the floor. */
        val dead = HashSet<Long>()
        val dropped = ArrayList<Pair<Long, HaloMarker>>()
        for (i in 0 until max) {
            val salt = u16(table, i * 12)
            if (salt == 0) continue
            val type = table.get(i * 12 + 3).toInt() and 0xFF
            if (type > 3) continue
            val handle = (salt.toLong() shl 16) or i.toLong()
            if (handle == playerHandle || handle == myVehicle) continue
            val o = GuestRam.read(phys(u32(table, i * 12 + 8)), HEAD) ?: continue
            if (type == 0 && o.getFloat(0x90) <= 0f) { dead += handle; continue }
            // Riding in a vehicle, or a vehicle's own gun: the vehicle shows instead.
            if (u32(o, ATTACHED) != NONE) continue
            val owner = u32(o, OWNER)
            val x = o.getFloat(0x0C); val y = o.getFloat(0x10); val z = o.getFloat(0x14)
            val dx = x - me[0]; val dy = y - me[1]; val dz = z - me[2]
            val d2 = dx * dx + dy * dy + dz * dz
            val kind = when (type) {
                0 -> unitKind(o.get(TEAM).toInt() and 0xFF)
                1 -> HaloMarkerKind.VEHICLE
                else -> if (tagName(u32(o, 0))?.contains("health pack") == true) HaloMarkerKind.HEALTH
                        else HaloMarkerKind.WEAPON
            }
            val range = when (kind) {
                HaloMarkerKind.VEHICLE -> VEHICLE_RANGE
                HaloMarkerKind.WEAPON, HaloMarkerKind.HEALTH -> PICKUP_RANGE
                else -> UNIT_RANGE
            }
            if (d2 > range * range) continue
            when {
                type < 2 || owner == NONE -> out += HaloMarker(kind, x, y, z)
                else -> dropped += owner to HaloMarker(kind, x, y, z)   // held: by whom?
            }
        }
        for ((holder, m) in dropped) if (holder in dead) out += m
        return out
    }

    /**
     * Friend or foe by the unit's team (Halo's own, which its motion tracker
     * colours by): humans are always on the player's side, the Covenant and
     * the Flood never.  The Sentinels change sides: they fight with the
     * player in 343 Guilty Spark and The Library (c10, c20) and against them
     * from Two Betrayals on -- the one allegiance Halo's scripts change.
     */
    private fun unitKind(team: Int): HaloMarkerKind = when (team) {
        TEAM_PLAYER, TEAM_HUMAN -> HaloMarkerKind.ALLY
        TEAM_COVENANT, TEAM_FLOOD -> HaloMarkerKind.ENEMY
        TEAM_SENTINEL -> if (map in SENTINELS_FRIENDLY) HaloMarkerKind.ALLY else HaloMarkerKind.ENEMY
        else -> HaloMarkerKind.NEUTRAL
    }

    private fun named(b: ByteBuffer, name: String): Boolean {
        for (i in name.indices) if (b.get(i).toInt() != name[i].code) return false
        return b.get(name.length).toInt() == 0 && b.getInt(0x28) == SIGNATURE
    }

    /**
     * The player profile in use, null until the player has picked one.  It is
     * in the game's own data, which is not at a fixed physical address: this
     * goes through the page tables.
     */
    override fun profile(): HaloProfile? {
        val p = readProgram(PROFILE, 0x30) ?: return null
        if (u32(p, 0) and 0x80000000L == 0L) return null            // none loaded
        val name = StringBuilder()
        for (i in 0 until 12) { val c = p.getShort(4 + 2 * i).toInt().toChar(); if (c == '\u0000') break; name.append(c) }
        if (name.isEmpty() || name.length > 11 || name.any { it < ' ' }) return null
        val levels = List(LEVEL_COUNT) { p.get(0x20 + it).toInt() and 0xFF }
        val last = u16(p, 0x2A)
        if (levels.any { it > 0x1F } || last >= LEVEL_COUNT) return null
        return HaloProfile(name.toString(), levels.map { it != 0 }, last)
    }

    private fun speed(o: ByteBuffer): Float? {
        val x = o.getFloat(VELOCITY); val y = o.getFloat(VELOCITY + 4); val z = o.getFloat(VELOCITY + 8)
        return (sqrt(x * x + y * y + z * z) * TICKS).takeIf { it < 1000f }      // false for NaN too
    }

    /** A Banshee, or a dropship (as a passenger), by its tag's name. */
    private fun flies(tag: Long) = vehicleName(tag).let { n -> FLIERS.any { it in n } }

    private fun vehicleName(tag: Long): String {
        if (tag != vehicleTag) {
            vehicleTag = tag
            vehicleName = (tagName(tag) ?: "").substringAfterLast('\\').replace('_', ' ')
        }
        return vehicleName
    }
    private var vehicleTag = -1L
    private var vehicleName = ""

    /**
     * The player's shields, health, grenades and weapon.  Offsets are the PC
     * game's (well known) less 0x50, checked against RAM dumps of four saves
     * (2026-12-27); the magazine alone is elsewhere, at 0x25E.
     */
    private fun vitals(): HaloVitals? {
        val u = GuestRam.read(obj, UNIT_SIZE) ?: return null
        val shield = u.getFloat(0x94); val health = u.getFloat(0x90)
        if (!(health > 0f && health <= 1f) || !(shield >= 0f && shield < 10f)) return null
        val at = u16(u, 0x2A2)
        val weapon = if (at < 4) weapon(u32(u, 0x2A8 + at * 4)) else null
        return HaloVitals(shield, health, u.get(0x2CE).toInt() and 0xFF, u.get(0x2CF).toInt() and 0xFF,
                          u.get(0x2CC).toInt() == 1, weapon)
    }

    private fun weapon(handle: Long): HaloWeapon? {
        if (handle == NONE) return null
        val oh = GuestRam.read(OBJECT_HDR, 0x38) ?: return null
        val i = handle and 0xFFFF
        if (i >= u16(oh, 0x20)) return null
        val e = GuestRam.read(phys(u32(oh, 0x34)) + i * 12, 12) ?: return null
        val w = GuestRam.read(phys(u32(e, 8)), 0x264) ?: return null
        val tag = u32(w, 0)
        if (tag != weaponTag) {
            weaponName = tagName(tag)?.substringAfterLast('\\') ?: return null
            /* The tag's first magazine: the rounds carried at most, and in one magazine. */
            val entry = GuestRam.read(phys(tagArray) + (tag and 0xFFFF) * 32, 32) ?: return null
            val mags = GuestRam.read(phys(u32(entry, 20)) + 0x4F0, 8) ?: return null
            val m = if (u32(mags, 0) in 1..2) GuestRam.read(phys(u32(mags, 4)), 12) else null
            weaponCarries = m?.let { u16(it, 8) } ?: 0; weaponSize = m?.let { u16(it, 10) } ?: 0
            weaponTag = tag
        }
        val charge = if (weaponCarries == 0) ((1f - w.getFloat(0x1F0)).coerceIn(0f, 1f) * 100).roundToInt() else null
        return HaloWeapon(weaponName, u16(w, 0x260), u16(w, 0x25E), weaponSize, charge,
                          w.getFloat(0x1EC).coerceIn(0f, 1f))
    }
    private var weaponTag = -1L
    private var weaponName = ""
    private var weaponCarries = 0
    private var weaponSize = 0

    override fun tick(): HaloSnapshot? {
        // Reloads the level's tables when the tag index changes (a new level, or a load).
        val now = System.currentTimeMillis()
        if (!loadTags(now)) { key = null; return null }
        val loaded = sections.filter { s ->
            GuestRam.read(s.tagEntry + 20, 4)?.let { u32(it, 0) != 0L } == true
        }
        val section = loaded.singleOrNull()
        if (section == null) key = null
        val goal = objective()
        if (obj < 0 || now - objAt > 2000) { obj = findObject(); objAt = now }
        if (obj < 0) return HaloSnapshot(map, section, -1, null, null, objective = goal)
        /* The player, or the vehicle they are in: a rider's own position is
         * relative to it, and put the map at the level's origin. */
        val (o, vehicle, addr) = GuestRam.read(obj, HEAD)?.let { root(it, obj) } ?: return HaloSnapshot(map, section, -1, null, null, objective = goal)
        val pos = floatArrayOf(o.getFloat(0x0C), o.getFloat(0x10), o.getFloat(0x14))
        val body = HaloBody(addr, vehicle != NONE)
        val fwd = body.heading(o)
        if (pos.any { it.isNaN() || it > 1e5f || it < -1e5f }) return HaloSnapshot(map, section, -1, null, null, objective = goal)
        val cluster = u16(o, 0x4C).let { if (it == 0xFFFF) -1 else it }
        return HaloSnapshot(map, section, cluster, pos, fwd,
                            vehicle != NONE && flies(u32(o, 0)),
                            if (vehicle != NONE) speed(o) else null,
                            if (vehicle != NONE) HaloVehicle(vehicleName(u32(o, 0)), o.getFloat(0x90).coerceIn(0f, 1f)) else null, markers(pos, vehicle), waypoints(), goal,
                            body, vitals())
    }

    companion object {
        const val TAG_INDEX = 0x3A6000L
        /** Virtual: a handle (its top bit set with a profile loaded), the name
         *  (UTF-16, 11 characters at most) at +4, a byte per campaign level at
         *  +0x20, not 0 once finished, and the last level's number at +0x2A. */
        private const val PROFILE = 0x2E3420L
        const val LEVEL_COUNT = 10
        const val PLAYERS_HDR = 0x213C50L
        const val OBJECT_HDR = 0xB9370L
        /** The waypoint table, and the pointer to the current objective, both in
         *  the game state block, which is always at the same place. */
        const val NAV_POINTS = 0x628B0L
        const val OBJECTIVE = 0x62550L
        /** In an object: the handle of a weapon's owner, and of the object this
         *  one is attached to; NONE if there is none. */
        private const val OWNER = 0x74
        /** In an object: its velocity, world units a game tick, and the ticks in a second. */
        private const val VELOCITY = 0x18
        private const val TICKS = 30f
        private const val ATTACHED = 0xCC
        private const val NONE = 0xFFFFFFFFL
        private val FLIERS = listOf("banshee", "pelican", "dropship")
        private const val TAGS_MS = 2000L
        /** How much of the player's unit [vitals] reads. */
        private const val UNIT_SIZE = 0x2D0
        /** How much of an object is read. */
        private const val HEAD = ATTACHED + 4
        /** World units (about 3 m each): units this close show, about Halo's
         *  own sense of "nearby"; vehicles from further, as landmarks;
         *  pickups only close by, so a battlefield's dropped guns stay calm. */
        const val UNIT_RANGE = 16f
        const val VEHICLE_RANGE = 60f
        const val PICKUP_RANGE = 10f
        /** In a unit: its team (byte), found on the Thor in The Library:
         *  Flood 4, Sentinels and the Monitor 5. */
        private const val TEAM = 0x68
        const val TEAM_PLAYER = 1; const val TEAM_HUMAN = 2; const val TEAM_COVENANT = 3
        const val TEAM_FLOOD = 4; const val TEAM_SENTINEL = 5
        private val SENTINELS_FRIENDLY = setOf("c10", "c20")
        private const val SIGNATURE = 0x64407440       // '@t@d'
    }
}

/**
 * One section's geometry, from its collision BSP, as the Mac export builds it
 * (tools/halo-map/export.py): vertices, edges with the angle between their two
 * faces, and the faces as triangles -- each with the rooms (clusters) it
 * borders, how much it faces up, and a material class.
 *
 * A face often borders several rooms (a floor running through a doorway), so
 * faces carry a room *set*: an index into [roomSets].
 */
class HaloSection(
    val ref: HaloSectionRef,
    val verts: FloatArray,
    /** Edge vertex pairs. */
    val eidx: IntArray,
    /** Angle between the two faces, degrees (180 at an open edge). */
    val eang: IntArray,
    /** Each face's normal z x100, two per edge. */
    val eup: IntArray,
    /** Each face's room set ([NO_ROOMS] none), two per edge. */
    val ecl: IntArray,
    /** Each face's material class, two per edge. */
    val emat: IntArray,
    val tri: IntArray,
    val triUp: IntArray,
    /** Each triangle's room set. */
    val triCl: IntArray,
    val triMat: IntArray,
    val clusters: Int,
    /** The distinct sets of rooms faces border, each sorted. */
    val roomSets: Array<IntArray>,
    /** For each room, those under a large opening in its floor; empty if not known. */
    private val drops: Array<IntArray> = emptyArray(),
) {
    val edges get() = eang.size
    fun below(c: Int): IntArray = drops.getOrElse(c) { NONE }
    val tris get() = triUp.size

    /** Per room: min x, y, z, max x, y, z (empty: min > max). */
    val roomBox = FloatArray(clusters * 6).also { b ->
        for (c in 0 until clusters) { for (k in 0..2) { b[c*6+k] = Float.MAX_VALUE; b[c*6+3+k] = -Float.MAX_VALUE } }
        for (t in 0 until tris) {
            val rs = triCl[t]; if (rs < 0) continue
            for (c in roomSets[rs]) for (k in 0..2) { val v = tri[3*t+k]
                for (a in 0..2) { val x = verts[3*v+a]
                    if (x < b[c*6+a]) b[c*6+a] = x
                    if (x > b[c*6+3+a]) b[c*6+3+a] = x } }
        }
    }

    fun roomDiagonal(c: Int): Float {
        if (c !in 0 until clusters || roomBox[c*6] > roomBox[c*6+3]) return 0f
        val dx = roomBox[c*6+3] - roomBox[c*6]; val dy = roomBox[c*6+4] - roomBox[c*6+1]
        val dz = roomBox[c*6+5] - roomBox[c*6+2]
        return sqrt(dx*dx + dy*dy + dz*dz)
    }

    /** The level's outside: rooms too big to be anywhere you walk.  Never drawn. */
    val boundary = BooleanArray(clusters) { roomDiagonal(it) > 800f }

    /** Whether any room of set [rs] passes [f] (false for [NO_ROOMS]). */
    inline fun anyRoom(rs: Int, f: (Int) -> Boolean): Boolean {
        if (rs !in roomSets.indices) return false
        for (c in roomSets[rs]) if (f(c)) return true
        return false
    }

    /** The height of the floor of [faces] straight below [p], no more than [reach] down; null without one. */
    internal fun floorOf(faces: IntArray, p: FloatArray, reach: Float): Float? {
        var best: Float? = null
        for (t in faces) {
            if (triUp[t] <= 0) continue
            val a = tri[3*t] * 3; val b = tri[3*t+1] * 3; val c = tri[3*t+2] * 3
            val ax = verts[a] - p[0]; val ay = verts[a+1] - p[1]; val bx = verts[b] - p[0]; val by = verts[b+1] - p[1]
            val cx = verts[c] - p[0]; val cy = verts[c+1] - p[1]
            val u = bx*cy - by*cx; val v = cx*ay - cy*ax; val w = ax*by - ay*bx; val sum = u + v + w
            if (sum == 0f || u * sum < 0 || v * sum < 0 || w * sum < 0) continue
            val z = (u * verts[a+2] + v * verts[b+2] + w * verts[c+2]) / sum
            if (z < p[2] + 0.5f && z > p[2] - reach && (best == null || z > best)) best = z
        }
        return best
    }

    /** Natural ground anywhere: an outdoor level (coarser edges read better there). */
    val outdoor = triMat.any { it == NATURAL }

    /** Edges and faces the map may ever draw, for [RevealStore.saveShape]. */
    internal fun write(o: java.io.DataOutputStream) {
        val all = drawable { true }
        fun ints(a: IntArray, at: IntArray, per: Int, put: (Int) -> Unit) { for (i in at) for (k in 0 until per) put(a[i * per + k]) }
        o.writeInt(all.edges.size); o.writeInt(all.faces.size); o.writeInt(roomSets.size)
        for (x in verts) o.writeFloat(x)
        for (s in roomSets) { o.writeShort(s.size); for (c in s) o.writeShort(c) }
        ints(eidx, all.edges, 2, o::writeInt); ints(ecl, all.edges, 2, o::writeShort); ints(emat, all.edges, 2, o::writeByte)
        ints(tri, all.faces, 3, o::writeInt); ints(triCl, all.faces, 1, o::writeShort)
        ints(triMat, all.faces, 1, o::writeByte); ints(triUp, all.faces, 1, o::writeByte)
    }

    /**
     * The edges and faces to draw, the Mac viewer's rebuild(): no ceilings (the
     * cutaway), nothing that only borders the outside.  One shows once any
     * room it borders is explored, [room]; natural ground, once its corners
     * have been [seen].
     */
    internal fun drawable(seen: BooleanArray? = null, room: (Int) -> Boolean): Explored {
        val minAngle = if (outdoor) 50 else 30
        fun hidden(m: Int) = m == WATER || m == INVISIBLE
        fun low(m: Int) = m == NATURAL || hidden(m)
        fun roomOn(rs: Int) = anyRoom(rs) { !boundary[it] && room(it) }
        fun out(rs: Int) = !anyRoom(rs) { !boundary[it] }
        fun saw(i: Int) = seen == null || seen[i]
        val edges = Ints(); val faces = Ints()
        for (e in 0 until this.edges) {
            if (eang[e] < minAngle || (eup[2*e] < CEILING && eup[2*e+1] < CEILING)) continue
            val ma = emat[2*e]; val mb = emat[2*e+1]
            if (hidden(ma) && hidden(mb)) continue
            val a = ecl[2*e]; val b = ecl[2*e+1]
            if (out(a) && out(b)) continue
            if (if (low(ma) && low(mb)) saw(eidx[2*e]) && saw(eidx[2*e+1]) else roomOn(a) || roomOn(b)) edges.add(e)
        }
        for (t in 0 until tris) {
            val c = triCl[t]; val m = triMat[t]
            if (triUp[t] < CEILING || m >= WATER || out(c)) continue
            if (if (m == NATURAL) saw(tri[3*t]) && saw(tri[3*t+1]) && saw(tri[3*t+2]) else roomOn(c)) faces.add(t)
        }
        return Explored(edges.toArray(), faces.toArray())
    }

    companion object {
        private val NONE = IntArray(0)
        private const val CEILING = -70          // face normal z x100
        const val NO_ROOMS = -1

        /** What [write] wrote.  The edges were chosen by angle then; they all count as sharp now. */
        internal fun read(i: java.io.DataInputStream, name: String, clusters: Int, verts: Int): HaloSection {
            val ne = i.readInt(); val nt = i.readInt(); val ns = i.readInt()
            if (ne !in 0..MANY || nt !in 0..MANY || ns !in 0..MANY || verts !in 0..MANY || clusters !in 0..MANY) throw java.io.IOException("not a shape")
            val v = FloatArray(verts * 3) { i.readFloat() }
            val sets = Array(ns) { IntArray(i.readUnsignedShort()) { i.readUnsignedShort() } }
            val eidx = IntArray(ne * 2) { i.readInt() }
            val ecl = IntArray(ne * 2) { i.readShort().toInt() }; val emat = IntArray(ne * 2) { i.readByte().toInt() }
            val tri = IntArray(nt * 3) { i.readInt() }; val triCl = IntArray(nt) { i.readShort().toInt() }
            val triMat = IntArray(nt) { i.readByte().toInt() }; val triUp = IntArray(nt) { i.readByte().toInt() }
            if (eidx.any { it !in 0 until verts } || tri.any { it !in 0 until verts } ||
                sets.any { s -> s.any { it >= clusters } }) throw java.io.IOException("not a shape")
            return HaloSection(HaloSectionRef(-1, name, 0, 0, 0), v, eidx, IntArray(ne) { 180 }, IntArray(ne * 2), ecl, emat,
                               tri, triUp, triCl, triMat, clusters, sets)
        }
        private const val MANY = 4_000_000
        const val OTHER = 0; const val NATURAL = 1; const val WATER = 2; const val INVISIBLE = 3; const val GLASS = 4

        // Halo's global material types (collision material +18).
        private val NATURAL_TYPES = setOf(0, 1, 2, 3, 29, 31)      // dirt, sand, stone, snow, leaves, ice
        private val STRUCTURE_WORDS = listOf("ladder", "stair", "bridge", "ceramic", "engine")
        private const val WATER_TYPE = 28; private const val GLASS_TYPE = 9

        /** Build [ref]'s geometry from its BSP block in guest RAM; null if it does not parse. */
        internal fun load(live: HaloLive, ref: HaloSectionRef): HaloSection? = try {
            parse(live, ref)
        } catch (e: IndexOutOfBoundsException) { null }

        private fun parse(live: HaloLive, ref: HaloSectionRef): HaloSection? {
            if (ref.size <= 0 || ref.size > 32 shl 20) return null
            val b = GuestRam.read(phys(ref.loadAddress), ref.size) ?: return null
            fun v(va: Long): Int = (va - ref.loadAddress).toInt()
            val sb = v(u32(b, 0))
            val e = v(u32(b, sb + 0xB4))
            val blockN = IntArray(8) { b.getInt(e + it * 12) }
            val blockAt = IntArray(8) { v(u32(b, e + it * 12 + 4)) }
            val nPlanes = blockN[1]; val pAt = blockAt[1]
            val ns = blockN[5]; val sAt = blockAt[5]
            val ne = blockN[6]; val eAt = blockAt[6]
            val nv = blockN[7]; val vAt = blockAt[7]
            fun planeN(s: Int, k: Int): Float {
                val p = u32(b, sAt + s * 12)
                val n = b.getFloat(pAt + ((p and 0x7FFFFFFF).toInt()) * 16 + k * 4)
                return if (p and 0x80000000L != 0L) -n else n
            }
            fun surfMat(s: Int) = u16(b, sAt + s * 12 + 10)
            if (nPlanes <= 0 || ns <= 0 || ne <= 0 || nv <= 0) return null

            // Surfaces to rooms: each collision leaf's 2D BSP refs lead down to the surfaces
            // that bound it; the structure leaf alongside it has the room.
            val leafN = b.getInt(sb + 0xE0); val leafAt = v(u32(b, sb + 0xE4))
            val leafCluster = IntArray(leafN) { u16(b, leafAt + it * 16 + 8) }
            val clusters = (leafCluster.maxOrNull() ?: -1) + 1
            val surfRooms = arrayOfNulls<IntArray>(ns)           // small sorted sets; usually one room
            val cleafN = blockN[2]; val clAt = blockAt[2]; val refAt = blockAt[3]; val refN = blockN[3]
            val nodeAt = blockAt[4]; val nodeN = blockN[4]
            val stack = IntArray(4096)
            for (li in 0 until minOf(cleafN, leafN)) {
                val cl = leafCluster[li]
                val cnt = u16(b, clAt + li * 8 + 2); val first = b.getInt(clAt + li * 8 + 4)
                for (r in first until first + cnt) {
                    if (r !in 0 until refN) continue
                    var sp = 0; stack[sp++] = b.getInt(refAt + r * 8 + 4)
                    while (sp > 0) {
                        val n = stack[--sp]
                        if (n < 0) {                                       // high bit: a surface
                            val s = n and 0x7FFFFFFF
                            if (s < ns && cl < clusters) {
                                val cur = surfRooms[s]
                                if (cur == null) surfRooms[s] = intArrayOf(cl)
                                else if (cl !in cur) surfRooms[s] = (cur + cl).also { it.sort() }
                            }
                        } else if (n < nodeN && sp < stack.size - 2) {
                            stack[sp++] = b.getInt(nodeAt + n * 20 + 12)
                            stack[sp++] = b.getInt(nodeAt + n * 20 + 16)
                        }
                    }
                }
            }

            // Each distinct set once; faces refer to it by index.
            val setIds = HashMap<List<Int>, Int>(); val sets = ArrayList<IntArray>()
            val surfSet = IntArray(ns) { si ->
                val r = surfRooms[si] ?: return@IntArray NO_ROOMS
                setIds.getOrPut(r.asList()) { sets += r; sets.size - 1 }
            }

            // Material classes, from the collision materials' types and shader names.
            val matN = b.getInt(sb + 0xA4); val matAt = v(u32(b, sb + 0xA8))
            val matClass = IntArray(matN) { i ->
                val leaf = (live.tagName(u32(b, matAt + i * 20 + 12)) ?: "").lowercase().substringAfterLast('\\')
                val type = u16(b, matAt + i * 20 + 18)
                when {
                    "invisible" in leaf -> INVISIBLE
                    type == WATER_TYPE -> WATER
                    type == GLASS_TYPE -> GLASS
                    type in NATURAL_TYPES && STRUCTURE_WORDS.none { it in leaf } -> NATURAL
                    else -> OTHER
                }
            }
            fun mcls(s: Int) = if (s !in 0 until ns) INVISIBLE else surfMat(s).let { if (it < matN) matClass[it] else OTHER }
            fun nomat(s: Int) = s !in 0 until ns || surfMat(s) == 0xFFFF

            val verts = FloatArray(nv * 3) { b.getFloat(vAt + (it / 3) * 16 + (it % 3) * 4) }
            val eidx = ArrayList<Int>(); val eang = ArrayList<Int>(); val eup = ArrayList<Int>()
            val ecl = ArrayList<Int>(); val emat = ArrayList<Int>()
            for (i in 0 until ne) {
                val o = eAt + i * 24
                val v0 = b.getInt(o); val v1 = b.getInt(o + 4)
                val ls = b.getInt(o + 16); val rs = b.getInt(o + 20)
                if (v0 !in 0 until nv || v1 !in 0 until nv) continue
                if (nomat(ls) && nomat(rs)) continue
                val lok = ls in 0 until ns; val rok = rs in 0 until ns
                val ang: Int; val ua: Int; val ub: Int
                if (lok && rok) {
                    val d = (planeN(ls, 0) * planeN(rs, 0) + planeN(ls, 1) * planeN(rs, 1) +
                             planeN(ls, 2) * planeN(rs, 2)).coerceIn(-1f, 1f)
                    ang = Math.toDegrees(acos(d.toDouble())).roundToInt()
                    ua = (planeN(ls, 2) * 100).toInt(); ub = (planeN(rs, 2) * 100).toInt()
                } else {
                    ang = 180
                    val s = if (lok) ls else rs
                    ua = if (s in 0 until ns) (planeN(s, 2) * 100).toInt() else 0; ub = ua
                }
                eidx += v0; eidx += v1; eang += minOf(ang, 180); eup += ua; eup += ub
                ecl += if (lok) surfSet[ls] else NO_ROOMS; ecl += if (rok) surfSet[rs] else NO_ROOMS
                emat += mcls(ls); emat += mcls(rs)
            }

            val tri = ArrayList<Int>(); val triUp = ArrayList<Int>(); val triCl = ArrayList<Int>()
            val triMat = ArrayList<Int>()
            val loop = IntArray(64)
            for (s in 0 until ns) {
                val mat = surfMat(s)
                if (mat == 0xFFFF) continue
                val first = b.getInt(sAt + s * 12 + 4)
                var e2 = first; var n = 0
                while (n < 64) {
                    if (e2 !in 0 until ne) break
                    val o = eAt + e2 * 24
                    if (b.getInt(o + 16) == s) { loop[n++] = b.getInt(o); e2 = b.getInt(o + 8) }
                    else { loop[n++] = b.getInt(o + 4); e2 = b.getInt(o + 12) }
                    if (e2 == first) break
                }
                val up = (planeN(s, 2) * 100).toInt()
                val mk = if (mat < matN) matClass[mat] else OTHER
                for (k in 1 until n - 1) {
                    if (loop[0] !in 0 until nv || loop[k] !in 0 until nv || loop[k + 1] !in 0 until nv) continue
                    tri += loop[0]; tri += loop[k]; tri += loop[k + 1]
                    triUp += up; triCl += surfSet[s]; triMat += mk
                }
            }
            return HaloSection(ref, verts, eidx.toIntArray(), eang.toIntArray(), eup.toIntArray(),
                               ecl.toIntArray(), emat.toIntArray(), tri.toIntArray(), triUp.toIntArray(),
                               triCl.toIntArray(), triMat.toIntArray(), clusters, sets.toTypedArray())
        }
    }
}
