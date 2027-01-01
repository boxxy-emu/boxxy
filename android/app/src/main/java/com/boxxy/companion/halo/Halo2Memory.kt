package com.boxxy.companion.halo

import com.boxxy.companion.GuestRam
import com.boxxy.companion.GuestRam.phys
import com.boxxy.companion.GuestRam.u16
import com.boxxy.companion.GuestRam.u32
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Halo 2 (Xbox) in guest memory.  Verified on the Thor 2026-12-28 in The
 * Armory and Cairo Station, with the game as on the disc and with its 1.5 update (tools/halo-map/live.py
 * and h2.py have the same reads, for the Mac viewer):
 *
 *  - Tag index at 0x61000: the tag table's address at +8, the scenario's tag id
 *    at +0xC, the number of tags at +0x18, 'tags' at +0x1C.  Entries are 16
 *    bytes: class (reversed), id, data, size.  The names stay on the disc.
 *  - The scenario's sections at +0x210: 68 bytes each -- file offset, size,
 *    load address, ..., sbsp tag id at +20.  As in Halo, a section's whole block
 *    sits at its load address, and the loaded one is the only sbsp entry with a
 *    data pointer.
 *  - Data arrays carry '@t@d' at +0x2C and their data at +0x44, the number of
 *    entries at +0x20.  "players": the player's unit at +0x2C of the first.
 *    "object": 12-byte entries, salt at 0, the object at +8.
 *  - An object: tag 0, what it is attached to +0x14, room +0x2C, position +0x64,
 *    forward +0x70, up +0x7C, velocity +0x88; a unit's aim +0x150.
 *    Its health and shield at most +0xE4 and +0xE8 (Master Chief 30 and 70), and the
 *    part left of each +0xEC and +0xF0; a dead one's health is 0 or less, and so is
 *    that of the bodies a level is dressed with.  A unit's team +0x138.
 *  - The player's unit: the number of the weapon in hand +0x212 (a second one +0x213, or -1), their handles from
 *    +0x218, the grenade thrown next +0x23C (0 frag, 1 plasma), frags +0x23E and
 *    plasmas +0x23F.  Checked by writing them: the game showed the same.
 *  - Machines (lifts, doors) are objects too, type 7.  Any object: at +0x114 the size
 *    and at +0x116 the offset in it of its parts' places, 52 bytes each (scale, forward,
 *    left, up, position).  Its tag has its model at +0x38, and that its collision model
 *    at +0xC: from +0x1C regions (12 bytes), in each from +4 permutations (20), in each
 *    from +4 the shapes (68): the part's number, and at +4 a BSP like a section's.
 *  - A weapon: heat +0x180 and battery used +0x184 (0 to 1), rounds in reserve
 *    +0x22A and loaded +0x22C; its tag's magazines at +0x2C0 (reserve at most +8,
 *    in a magazine +10).
 *  - Cutscenes: at 0x2F509D0 the black bars' extent (a float) and three bytes, all
 *    1 in The Heretic and Cairo Station's opening and 0 in play.
 *  - Objectives: five numbers at 0x2F509BC, 0 not given yet, 1 given, 2 finished.
 *    The scripts' objectives_show_up_to and objectives_finish_up_to set them (the
 *    executable, by a pointer at 0x502248).  Their texts, in the same order, are
 *    the string list at the scenario's +956: for each language, from +16, the first
 *    string's number and how many.  The globals (tag id at +0x10 of the tag index)
 *    hold the languages' strings from +392, 28 bytes each: where the
 *    strings' entries are (id, offset into the text), the text, how many, its size,
 *    .., and at +24 1 for the language in use.  The text is UTF-8.
 *  - The players' profiles are in the program's own data, elsewhere in each version
 *    of it ([PROFILES], by the program's date at 0x10114): flags (0x10 in use), the
 *    name in UTF-16 at +0x20, the level played last +0x74, and from +0x104, for each
 *    difficulty, the furthest level finished or -1 (the game's own profile screen
 *    takes the highest of them).  Levels go by number: 101 is 01a, 105 is 01b.
 */
internal class Halo2Live : HaloSource {
    private var level: Halo2Level? = null
    override var sections: List<HaloSectionRef> = emptyList(); private set
    override var joins: List<HaloJoin> = emptyList(); private set
    private var tags = 0L
    private var tagsAt = 0L
    private var key = 0L
    /** The "players" and "object" arrays, wherever this version of the game has them. */
    private var players = PLAYERS_HDR
    private var objects = OBJECT_HDR
    private var searchedAt = 0L
    /** The objective last read, and which and of what level it is. */
    private var goalText: String? = null
    private var goalFor = -1
    private var goalKey = 0L

    override fun tick(): HaloSnapshot? {
        val now = System.currentTimeMillis()
        if (!loadTags(now)) { key = 0; return null }
        val lv = level ?: return HaloSnapshot("ui", null, -1, null, null)      // the main menu, or The Heretic, all cutscene
        val loaded = sections.filter { s -> GuestRam.read(s.tagEntry + 8, 4)?.let { u32(it, 0) != 0L } == true }
        val section = loaded.singleOrNull()
        if (section == null) key = 0
        val shown = section?.takeIf { it.index !in lv.cutscenes }
        /* In a cutscene the game may load another section and leave the player behind
         * in the old one: no map until it is over. */
        if (GuestRam.read(CINEMATIC, 8)?.get(5)?.toInt() == 1) return HaloSnapshot(lv.map, null, -1, null, null)
        val goal = objective()
        val none = HaloSnapshot(lv.map, shown, -1, null, null, objective = goal)
        if (!findArrays(now)) return none
        val (first, at) = playerObject() ?: return none
        /* The player, or the vehicle they are in: a rider's place is relative to it. */
        val (o, vehicle, addr) = root(first, at) ?: return none
        val craft = if (vehicle) VEHICLES[tagWords(u32(o, 0), VEHICLE, 0x4, 0x2E4)] ?: "" else ""
        val pos = FloatArray(3) { o.getFloat(POSITION + 4 * it) }
        if (pos.any { !it.isFinite() || it > 1e5f || it < -1e5f }) return none
        val body = HaloBody(addr, vehicle, POSITION, if (vehicle) FORWARD else AIM, UP)
        val cluster = u16(o, ROOM).let { if (it == 0xFFFF) -1 else it }
        return HaloSnapshot(lv.map, shown, cluster, pos, body.heading(o),
                            markers = markers(lv, pos, addr, at), movers = movers(pos),
                            speed = if (vehicle) speed(o) else null,
                            flying = vehicle && flies(u32(o, 0)),
                            vehicle = if (vehicle) HaloVehicle(craft, o.getFloat(HEALTH).coerceIn(0f, 1f)) else null,
                            body = body, vitals = vitals(at), objective = goal)
    }

    override fun load(ref: HaloSectionRef): HaloSection? = try {
        Halo2Geometry(ref).build()
    } catch (e: IndexOutOfBoundsException) { null }

    /** The first player's profile, null with none in use. */
    override fun profile(): HaloProfile? {
        val at = PROFILES[readProgram(PROGRAM_DATE, 4)?.getInt(0) ?: return null] ?: return null
        val p = readProgram(at, 0x114) ?: return null
        if (p.getInt(0) and 0x10 == 0) return null
        val name = StringBuilder()
        for (i in 0 until 16) { val c = p.getShort(0x20 + 2 * i).toInt().toChar(); if (c == '\u0000') break; name.append(c) }
        if (name.isEmpty() || name.length > 15 || name.any { it < ' ' }) return null
        val furthest = List(4) { p.getInt(0x104 + 4 * it) }
        // The Heretic is 1, and not in the list: there is nothing to play in it.
        if (furthest.any { it != -1 && it != HERETIC && it !in Halo2Level.NUMBERS }) return null
        val done = furthest.maxOf { Halo2Level.NUMBERS.indexOf(it) }
        return HaloProfile(name.toString(), Halo2Level.NUMBERS.indices.map { it <= done }, Halo2Level.NUMBERS.indexOf(p.getInt(0x74)))
    }

    private fun entry(id: Long) = tags + (id and 0xFFFF) * 16

    /** The level's tables; read again now and then, as [HaloLive] does and for the same reason. */
    private fun loadTags(now: Long): Boolean {
        val h = GuestRam.read(TAG_INDEX, 32) ?: return false
        if (h.getInt(0x1C) != TAGS) return false
        val table = u32(h, 8); val scnr = u32(h, 12); val count = u32(h, 0x18)
        if (count == 0L || count > 0x10000 || (scnr and 0xFFFF) >= count) return false
        if (key == (table shl 32 or count) && now - tagsAt < TAGS_MS) return true
        tags = phys(table)
        val e = GuestRam.read(entry(scnr), 16) ?: return false
        if (u32(e, 4) != scnr || u32(e, 8) == 0L) return false
        val r = GuestRam.read(phys(u32(e, 8)) + 528, 8) ?: return false
        val n = r.getInt(0)
        if (n !in 0..64) return false
        val list = if (n == 0) null else GuestRam.read(phys(u32(r, 4)), n * 68) ?: return false
        level = list?.let { Halo2Level.of(u32(it, 20)) }
        sections = (0 until n).map { i ->
            HaloSectionRef(i, "$i", u32(list!!, i * 68 + 8), list.getInt(i * 68 + 4), entry(u32(list, i * 68 + 20)))
        }
        joins = if (level == null) emptyList() else joins(phys(u32(e, 8)), n)
        if (key != (table shl 32 or count)) { turrets.clear(); shapes.clear(); weapons.clear(); vehicleTag = -1; wordsTag = -1 }     // other tags
        key = table shl 32 or count; tagsAt = now
        return true
    }

    /** Where sections change, as in Halo: the switches (+304, 14 bytes: trigger volume, from, to)
     *  and the volumes (+264, 68 bytes: forward at 12, up, a corner, the size). */
    private fun joins(scnr: Long, sections: Int): List<HaloJoin> {
        val b = GuestRam.read(scnr + 264, 48) ?: return emptyList()
        val volumes = b.getInt(0); val n = b.getInt(40)
        if (n !in 1..256 || volumes !in 1..4096) return emptyList()
        val list = GuestRam.read(phys(u32(b, 44)), n * 14) ?: return emptyList()
        val ends = ArrayList<IntArray>(); val boxes = ArrayList<FloatArray>()
        for (i in 0 until n) {
            val at = list.getShort(i * 14).toInt(); val from = list.getShort(i * 14 + 2).toInt(); val to = list.getShort(i * 14 + 4).toInt()
            if (at !in 0 until volumes || from !in 0 until sections || to !in 0 until sections || from == to) continue
            if (level?.cutscenes?.let { from in it || to in it } == true) continue
            val v = GuestRam.read(phys(u32(b, 4)) + at * 68 + 12, 48) ?: continue
            ends += intArrayOf(from, to)
            boxes += FloatArray(12) { k -> v.getFloat(4 * (if (k < 3) k + 6 else if (k < 9) k - 3 else k)) }
        }
        return HaloJoin.of(ends, boxes)
    }

    /** The latest objective given and not yet finished, in the game's language, or null. */
    private fun objective(): String? {
        val b = GuestRam.read(OBJECTIVES, 20) ?: return null
        val state = IntArray(5) { b.getInt(4 * it) }
        if (state.any { it !in 0..2 }) return null
        val n = state.lastIndexOf(1)
        if (n < 0) return null
        if (goalFor != n || goalKey != key) { goalText = objectiveText(n); goalFor = if (goalText == null) -1 else n; goalKey = key }
        return goalText
    }

    private fun objectiveText(n: Int): String? {
        val index = GuestRam.read(TAG_INDEX, 32) ?: return null
        fun data(id: Long, kind: Int): Long? = GuestRam.read(entry(id), 16)
            ?.takeIf { it.getInt(0) == kind && u32(it, 4) == id && u32(it, 8) != 0L }?.let { phys(u32(it, 8)) }
        val scenario = data(u32(index, 12), SCNR) ?: return null
        val list = GuestRam.read(scenario + 956, 4)?.let { data(u32(it, 0), UNIC) }?.let { GuestRam.read(it, 52) } ?: return null
        val languages = data(u32(index, 16), MATG)?.let { GuestRam.read(it + 392, LANGUAGES * 28) } ?: return null
        val k = (0 until LANGUAGES).firstOrNull { languages.get(28 * it + 24).toInt() == 1 } ?: return null
        if (n >= u16(list, 18 + 4 * k)) return null
        val string = u16(list, 16 + 4 * k) + n
        if (string >= u32(languages, 28 * k + 8)) return null
        val at = GuestRam.read(phys(u32(languages, 28 * k)) + 8 * string, 8)?.let { u32(it, 4) } ?: return null
        if (at >= u32(languages, 28 * k + 12)) return null
        val b = GuestRam.read(phys(u32(languages, 28 * k + 4)) + at, TEXT) ?: return null
        val bytes = ByteArray(TEXT) { b.get(it) }
        return String(bytes, 0, bytes.indexOf(0).let { if (it < 0) TEXT else it }, Charsets.UTF_8).trim().ifEmpty { null }
    }

    /** Whether both arrays are where they should be; looks for them now and then if not. */
    private fun findArrays(now: Long): Boolean {
        if (named(players, "players") && named(objects, "object")) return true
        if (now - searchedAt < SEARCH_MS) return false
        searchedAt = now
        var p = -1L; var o = -1L
        var at = SEARCH_FROM
        while (at < SEARCH_TO) {
            val b = GuestRam.read(at, SEARCH_STEP) ?: break
            for (i in 0 until SEARCH_STEP - HEADER step 4) if (b.getInt(i + 0x2C) == SIGNATURE) {
                if (p < 0 && isNamed(b, i, "players")) p = at + i
                if (o < 0 && isNamed(b, i, "object")) o = at + i
            }
            at += SEARCH_STEP - HEADER
        }
        if (p < 0 || o < 0) return false
        players = p; objects = o
        return true
    }

    private fun named(addr: Long, name: String) = GuestRam.read(addr, HEADER)?.let { isNamed(it, 0, name) } == true

    private fun isNamed(b: ByteBuffer, at: Int, name: String): Boolean {
        for (i in name.indices) if (b.get(at + i).toInt() != name[i].code) return false
        return b.get(at + name.length).toInt() == 0 && b.getInt(at + 0x2C) == SIGNATURE
    }

    private fun playerObject(): Pair<ByteBuffer, Long>? {
        val data = GuestRam.read(players + 0x44, 4)?.let { phys(u32(it, 0)) } ?: return null
        val unit = GuestRam.read(data + 0x2C, 4)?.let { u32(it, 0) } ?: return null
        return objectAt(unit)                                    // none: dead, or a cutscene
    }

    /** The object with [handle], and its address; null if there is none. */
    private fun objectAt(handle: Long, size: Int = HEAD): Pair<ByteBuffer, Long>? {
        if (handle == NONE) return null
        val h = GuestRam.read(objects, HEADER) ?: return null
        val i = handle and 0xFFFF
        if (i >= u32(h, 0x20)) return null
        val e = GuestRam.read(phys(u32(h, 0x44)) + i * 12, 12) ?: return null
        if (u16(e, 0).toLong() != handle shr 16) return null
        val addr = phys(u32(e, 8))
        return GuestRam.read(addr, size)?.let { it to addr }
    }

    /** What the object is attached to, or itself; whether that is another; and its address. */
    private fun root(o: ByteBuffer, addr: Long): Triple<ByteBuffer, Boolean, Long>? {
        var at = o; var from = addr; var other = false
        repeat(4) {
            val up = u32(at, ATTACHED)
            if (up == NONE) return Triple(at, other, from)
            val (b, a) = objectAt(up) ?: return null
            at = b; from = a; other = true
        }
        return null
    }

    /** Its velocity is in world units a second, unlike Halo's. */
    private fun speed(o: ByteBuffer): Float? {
        val x = o.getFloat(VELOCITY); val y = o.getFloat(VELOCITY + 4); val z = o.getFloat(VELOCITY + 8)
        return sqrt(x * x + y * y + z * z).takeIf { it < 1000f }      // false for NaN too
    }

    private fun vitals(unit: Long): HaloVitals? {
        val u = GuestRam.read(unit, UNIT) ?: return null
        val health = u.getFloat(HEALTH); val shield = u.getFloat(HEALTH + 4)
        if (!(health > 0f && health <= 1f) || !(shield >= 0f && shield < 10f)) return null
        fun held(at: Int) = u.get(at).toInt().let { if (it in 0..3) weapon(u32(u, WEAPONS + it * 4)) else null }
        return HaloVitals(shield, health, u.get(GRENADES + 2).toInt() and 0xFF, u.get(GRENADES + 3).toInt() and 0xFF,
                          u.get(GRENADES).toInt() == 1, held(IN_HAND), held(IN_HAND + 1))
    }

    private fun weapon(handle: Long): HaloWeapon? {
        val (w, _) = objectAt(handle, WEAPON_SIZE) ?: return null
        val tag = u32(w, 0)
        val kind = weapons[tag] ?: run {
            val e = GuestRam.read(entry(tag), 16) ?: return null
            if (e.getInt(0) != WEAPON) return null
            val t = GuestRam.read(phys(u32(e, 8)), 0x2C8) ?: return null
            val m = if (u32(t, 0x2C0) in 1..2) GuestRam.read(phys(u32(t, 0x2C4)), 12) else null
            val carries = m?.let { u16(it, 8) } ?: 0
            WeaponKind(weaponName(t, carries > 0), carries, m?.let { u16(it, 10) } ?: 0).also { weapons[tag] = it }
        }
        if (kind.name.isEmpty() && kind.carries == 0) return null          // bare hands
        val charge = if (kind.carries == 0) ((1f - w.getFloat(USED)).coerceIn(0f, 1f) * 100).toInt() else null
        return HaloWeapon(kind.name, u16(w, LOADED), u16(w, RESERVE), kind.rounds, charge, w.getFloat(HEAT).coerceIn(0f, 1f))
    }
    /** [carries] rounds at most besides the [rounds] in a magazine; 0 for one that runs on a charge. */
    private class WeaponKind(val name: String, val carries: Int, val rounds: Int)
    private val weapons = HashMap<Long, WeaponKind>()

    /** The game's names are on the disc only; these numbers in a weapon's tag tell it, in every level. */
    private fun weaponName(t: ByteBuffer, rounds: Boolean): String = when (t.getInt(0xB4) * 100 + t.getInt(0x104)) {
        1705 -> "Shotgun"; 905 -> "Sniper Rifle"; 903 -> "SMG"; 2302 -> "Battle Rifle"
        1802 -> "Rocket Launcher"; 804 -> "Magnum"; 1502 -> "Plasma Pistol"; 1103 -> "Needler"
        1105 -> if (rounds) "Brute Shot" else "Energy Sword"
        1602 -> if (t.getInt(0xAC) == 2) "Brute Plasma Rifle" else "Plasma Rifle"
        1707 -> "Beam Rifle"; 1603 -> "Carbine"; 1002 -> "Fuel Rod Gun"
        501, 500 -> "Sentinel Beam"; 1100 -> "Energy Sword"
        else -> ""
    }

    /** Two words of a tag of [kind], as one number; -1 if it is not that. */
    private fun tagWords(tag: Long, kind: Int, a: Int, b: Int): Long {
        if (tag != wordsTag) {
            val e = GuestRam.read(entry(tag), 16) ?: return -1
            val t = if (e.getInt(0) == kind) GuestRam.read(phys(u32(e, 8)), max(a, b) + 4) else null
            words = t?.let { (u32(it, a) shl 32) or u32(it, b) } ?: -1; wordsTag = tag
        }
        return words
    }
    private var wordsTag = -1L
    private var words = -1L

    /** Units, vehicles and dropped weapons around the player, as [HaloLive] has them. */
    private fun markers(lv: Halo2Level, me: FloatArray, ride: Long, unit: Long): List<HaloMarker> {
        val h = GuestRam.read(objects, HEADER) ?: return emptyList()
        val n = u32(h, 0x20).toInt().coerceIn(0, 4096)
        val table = GuestRam.read(phys(u32(h, 0x44)), n * 12) ?: return emptyList()
        val out = ArrayList<HaloMarker>()
        for (i in 0 until n) {
            if (u16(table, i * 12) == 0) continue
            val type = table.get(i * 12 + 3).toInt()
            if (type !in 0..3) continue
            val addr = phys(u32(table, i * 12 + 8))
            if (addr == ride || addr == unit) continue
            val o = GuestRam.read(addr, HEAD) ?: continue
            // Held, or riding in a vehicle, or a vehicle's own gun: the holder shows instead.
            if (u32(o, ATTACHED) != NONE) continue
            if (type == 0 && !(o.getFloat(HEALTH) > 0f)) continue
            val x = o.getFloat(POSITION); val y = o.getFloat(POSITION + 4); val z = o.getFloat(POSITION + 8)
            val dx = x - me[0]; val dy = y - me[1]; val dz = z - me[2]
            val d2 = dx * dx + dy * dy + dz * dz
            val kind = when (type) {
                0 -> unitKind(lv, o.get(TEAM).toInt() and 0xFF)
                1 -> if (turret(u32(o, 0))) HaloMarkerKind.WEAPON else HaloMarkerKind.VEHICLE
                else -> HaloMarkerKind.WEAPON
            }
            val range = when (kind) {
                HaloMarkerKind.VEHICLE -> HaloLive.VEHICLE_RANGE
                HaloMarkerKind.WEAPON -> HaloLive.PICKUP_RANGE
                else -> HaloLive.UNIT_RANGE
            }
            if (d2 <= range * range) out += HaloMarker(kind, x, y, z)
        }
        return out
    }

    /** Lifts and the like around the player: machines with a floor to stand on. */
    private fun movers(me: FloatArray): List<HaloMover> {
        val h = GuestRam.read(objects, HEADER) ?: return emptyList()
        val n = u32(h, 0x20).toInt().coerceIn(0, 4096)
        val table = GuestRam.read(phys(u32(h, 0x44)), n * 12) ?: return emptyList()
        val out = ArrayList<HaloMover>()
        for (i in 0 until n) {
            if (u16(table, i * 12) == 0 || table.get(i * 12 + 3).toInt() != MACHINE) continue
            val addr = phys(u32(table, i * 12 + 8))
            val o = GuestRam.read(addr, PLACES + 4) ?: continue
            if ((0..2).any { !(abs(o.getFloat(POSITION + 4 * it) - me[it]) < MOVER_RANGE) }) continue
            val size = u16(o, PLACES); val at = addr + u16(o, PLACES + 2)
            for ((part, shape) in shapes(u32(o, 0), at, size)) {
                val place = GuestRam.read(at + part * HaloMover.PLACE, HaloMover.PLACE)?.let { HaloMover.place(it) } ?: continue
                out += HaloMover(shape, at + part * HaloMover.PLACE, place, u16(o, ROOM).let { if (it == 0xFFFF) -1 else it })
            }
        }
        return out
    }

    /** By a machine's tag: its parts' numbers and shapes; none for a door or a switch. */
    private val shapes = HashMap<Long, List<Pair<Int, HaloShape>>>()
    private fun shapes(tag: Long, places: Long, size: Int) = shapes.getOrPut(tag) {
        fun data(id: Long): ByteBuffer? {
            if (id == NONE) return null
            val e = GuestRam.read(entry(id), 16)?.takeIf { u32(it, 4) == id && u32(it, 8) != 0L } ?: return null
            return GuestRam.read(phys(u32(e, 8)), e.getInt(12).coerceIn(0, 4 shl 20))
        }
        fun address(id: Long) = GuestRam.read(entry(id), 16)?.let { u32(it, 8) } ?: 0L
        try {
            val collision = data(tag)?.let { data(u32(it, 0x38)) }?.let { u32(it, 0xC) } ?: NONE
            val b = data(collision)
            if (b == null) emptyList() else Halo2Shapes(b, address(collision)).build { part ->
                if ((part + 1) * HaloMover.PLACE > size) null
                else GuestRam.read(places + part * HaloMover.PLACE, HaloMover.PLACE)?.let { HaloMover.place(it) }
            }
        } catch (e: IndexOutOfBoundsException) { emptyList() }
    }

    private val turrets = HashMap<Long, Boolean>()
    /** Bolted down: a gun to use, not a vehicle to find. */
    private fun turret(tag: Long): Boolean = turrets.getOrPut(tag) {
        val e = GuestRam.read(entry(tag), 16) ?: return false
        GuestRam.read(phys(u32(e, 8)) + VEHICLE_TYPE, 2)?.let { u16(it, 0) } == 6
    }

    /** Friend or foe by the unit's team, and by whom the level has you play. */
    private fun unitKind(lv: Halo2Level, team: Int): HaloMarkerKind = when (team) {
        1 -> HaloMarkerKind.ALLY
        2 -> if (lv.arbiter && lv.map != "08b_deltacontrol") HaloMarkerKind.ENEMY else HaloMarkerKind.ALLY       // humans
        3 -> if (lv.arbiter) HaloMarkerKind.ALLY else HaloMarkerKind.ENEMY       // Covenant
        4, 5, 6, 7 -> HaloMarkerKind.ENEMY                                       // Flood, Sentinels, heretics, the Prophets' own
        else -> HaloMarkerKind.NEUTRAL
    }

    /** A Banshee, or a dropship, by the vehicle type in its tag. */
    private fun flies(tag: Long): Boolean {
        if (tag != vehicleTag) {
            val e = GuestRam.read(entry(tag), 16) ?: return false
            val type = if (e.getInt(0) == VEHICLE) GuestRam.read(phys(u32(e, 8)) + VEHICLE_TYPE, 2)?.let { u16(it, 0) } else null
            vehicleFlies = type == 3 || type == 5; vehicleTag = tag
        }
        return vehicleFlies
    }
    private var vehicleTag = -1L
    private var vehicleFlies = false

    private companion object {
        const val TAG_INDEX = 0x61000L
        const val PLAYERS_HDR = 0x2D499F0L
        const val OBJECT_HDR = 0x2D83EB4L
        const val PROGRAM_DATE = 0x10114L
        /** Where the profiles are, by the program's date: the disc's, and the 1.5 update's. */
        val PROFILES = mapOf(0x4158CC50 to 0x54E8E0L, 0x4600A62B to 0x55D770L)
        const val HERETIC = 1
        const val CINEMATIC = 0x2F509D0L
        const val OBJECTIVES = 0x2F509BCL
        const val SCNR = 0x73636E72; const val UNIC = 0x756E6963; const val MATG = 0x6D617467
        const val LANGUAGES = 8
        /** More than the longest objective. */
        const val TEXT = 200
        const val HEADER = 0x48
        const val TAGS = 0x74616773                      // 'sgat'
        const val VEHICLE = 0x76656869                   // 'ihev'
        const val SIGNATURE = 0x64407440                 // '@t@d'
        const val NONE = 0xFFFFFFFFL
        const val ATTACHED = 0x14; const val ROOM = 0x2C
        const val POSITION = 0x64; const val FORWARD = 0x70; const val UP = 0x7C; const val AIM = 0x150
        const val HEAD = AIM + 12
        const val PLACES = 0x114; const val MACHINE = 7
        /** How far off they are shown, each way: as vehicles are. */
        const val MOVER_RANGE = HaloLive.VEHICLE_RANGE
        const val VELOCITY = 0x88; const val HEALTH = 0xEC; const val TEAM = 0x138
        const val IN_HAND = 0x212; const val WEAPONS = 0x218; const val GRENADES = 0x23C; const val UNIT = 0x240
        const val HEAT = 0x180; const val USED = 0x184; const val RESERVE = 0x22A; const val LOADED = 0x22C
        const val WEAPON_SIZE = 0x230
        const val WEAPON = 0x77656170                    // 'paew'
        /** In a vehicle's tag: 0 tank, 1 jeep, 3 dropship, 4 hovers, 5 flies, 6 a turret. */
        const val VEHICLE_TYPE = 0x1F0
        val VEHICLES = mapOf(
            0x3FB333333FD71BE1 to "Banshee", 0x3F89D92B3EC5EA2E to "Warthog", 0x3F4CCCCD3F9529BD to "Ghost",
            0x400CCCCD3FD53B36 to "Scorpion", 0x3FD9999A4015C504 to "Wraith", 0x3FA666663FD776C5 to "Spectre",
            0x40B333334038B855 to "Pelican", 0x40A6666641038F4B to "Phantom",
        )
        const val TAGS_MS = 2000L
        /** Another version of the game may keep its arrays elsewhere in its state. */
        const val SEARCH_MS = 5000L
        const val SEARCH_FROM = 0x2800000L; const val SEARCH_TO = 0x3400000L; const val SEARCH_STEP = 0x40000
    }
}

/** A campaign level: its file's name, and the sections no one plays in (cutscene sets, empty boxes). */
internal class Halo2Level(val map: String, val cutscenes: Set<Int>) {
    /** Played as the Arbiter. */
    val arbiter get() = map.take(2) in setOf("04", "06", "08")


    companion object {
        /** By the tag id of the level's first section, the same on every disc of the game. */
        private val LEVELS = mapOf(
            0xEC0A0A95 to Halo2Level("01a_tutorial", setOf()),
            0x83EB219C to Halo2Level("01b_spacestation", setOf(4, 5)),
            0xFFB61D6C to Halo2Level("03a_oldmombasa", setOf(3)),
            0x81641F8C to Halo2Level("03b_newmombasa", setOf(2)),
            0xF7BE1574 to Halo2Level("04a_gasgiant", setOf(1, 2, 4)),
            0xF80915BE to Halo2Level("04b_floodlab", setOf(2, 4)),
            0x81F01FA4 to Halo2Level("05a_deltaapproach", setOf(2)),
            0x80AE1E5E to Halo2Level("05b_deltatowers", setOf()),
            0xFFDB1D8F to Halo2Level("06a_sentinelwalls", setOf(3)),
            0xFE051C76 to Halo2Level("06b_floodzone", setOf()),
            0xFEF11D1C to Halo2Level("07a_highcharity", setOf(6, 7)),
            0xF91716CD to Halo2Level("07b_forerunnership", setOf(5, 6)),
            0xFA7D1834 to Halo2Level("08a_deltacliffs", setOf()),
            0xFE9E1D11 to Halo2Level("08b_deltacontrol", setOf(4)),
        )

        fun of(firstSection: Long): Halo2Level? = LEVELS[firstSection]

        /** In the order they are played: High Charity comes after Uprising. */
        val NAMES = mapOf(
            "01a_tutorial" to "The Armory", "01b_spacestation" to "Cairo Station",
            "03a_oldmombasa" to "Outskirts", "03b_newmombasa" to "Metropolis",
            "04a_gasgiant" to "The Arbiter", "04b_floodlab" to "The Oracle",
            "05a_deltaapproach" to "Delta Halo", "05b_deltatowers" to "Regret",
            "06a_sentinelwalls" to "Sacred Icon", "06b_floodzone" to "Quarantine Zone",
            "07a_highcharity" to "Gravemind", "08a_deltacliffs" to "Uprising",
            "07b_forerunnership" to "High Charity", "08b_deltacontrol" to "The Great Journey",
        )

        /** The game's own numbers for them. */
        val NUMBERS = NAMES.keys.map { it.take(2).toInt() * 100 + if (it[2] == 'a') 1 else 5 }
    }
}

/**
 * A Halo 2 section's geometry, as tools/halo-map/h2.py builds it: the section's
 * own collision BSP, and the pieces placed in it (crates, pillars, machinery:
 * each a BSP of its own, turned, scaled and moved).  A face is in the room just
 * in front of it; one of a piece that is buried in a wall, in the room most of
 * the piece is in.
 */
private class Halo2Geometry(private val ref: HaloSectionRef) {
    private val b = GuestRam.read(phys(ref.loadAddress), ref.size.coerceIn(0, 32 shl 20)) ?: ByteBuffer.allocate(0)
    private fun at(o: Int): Int = (u32(b, o + 4) - ref.loadAddress).toInt()
    private val verts = Floats()
    private val eidx = Ints(); private val eang = Ints(); private val eup = Ints(); private val ecl = Ints(); private val emat = Ints()
    private val tri = Ints(); private val triUp = Ints(); private val triCl = Ints(); private val triMat = Ints()
    private lateinit var classes: IntArray
    private lateinit var leaves: IntArray
    private lateinit var world: Bsp
    private var rooms = 0

    fun build(): HaloSection? {
        if (b.capacity() == 0 || b.getInt(SBSP + 20) == 0) return null
        val m = at(SBSP + 12)
        classes = IntArray(b.getInt(SBSP + 12)) { materialClass(b.getShort(m + it * 20 + 8).toInt(), u32(b, m + it * 20 + 16)) }
        val l = at(SBSP + 44)
        leaves = IntArray(b.getInt(SBSP + 44)) { b.getShort(l + it * 8).toInt() }
        rooms = b.getInt(SBSP + 156)
        if (rooms !in 1..0x7FFF) return null
        world = Bsp(b, at(SBSP + 20), ref.loadAddress)
        put(world, null)
        val s = at(SBSP + 312)
        val shapes = Array(b.getInt(SBSP + 312)) { Bsp(b, s + it * 200 + 112, ref.loadAddress) }
        val p = at(SBSP + 320)
        for (i in 0 until b.getInt(SBSP + 320)) {
            val shape = shapes.getOrNull(b.getShort(p + i * 88 + 52).toInt()) ?: continue
            if (shape.surfaces > 0 && shape.nodes > 0) put(shape, FloatArray(13) { b.getFloat(p + i * 88 + 4 * it) })
        }
        return HaloSection(ref, verts.toArray(), eidx.toArray(), eang.toArray(), eup.toArray(), ecl.toArray(), emat.toArray(),
                           tri.toArray(), triUp.toArray(), triCl.toArray(), triMat.toArray(), rooms,
                           Array(rooms) { intArrayOf(it) },              // a face is in one room: set n is room n
                           drops())
    }

    /** For each room, those under a large opening in its floor, from the portals between rooms. */
    private fun drops(): Array<IntArray> {
        val below = Array(rooms) { IntArray(0) }
        val p = at(SBSP + 92)
        for (i in 0 until b.getInt(SBSP + 92)) {
            val o = p + i * 36
            val one = b.getShort(o).toInt(); val two = b.getShort(o + 2).toInt()
            val n = b.getInt(o + 28)
            if (one !in 0 until rooms || two !in 0 until rooms || n !in 3..256) continue
            val v = at(o + 28)
            fun c(k: Int, axis: Int) = b.getFloat(v + (k % n) * 12 + axis * 4)
            var nx = 0f; var ny = 0f; var nz = 0f; var x = 0f; var y = 0f; var z = 0f
            for (k in 0 until n) {
                nx += (c(k, 1) - c(k + 1, 1)) * (c(k, 2) + c(k + 1, 2))
                ny += (c(k, 2) - c(k + 1, 2)) * (c(k, 0) + c(k + 1, 0))
                nz += (c(k, 0) - c(k + 1, 0)) * (c(k, 1) + c(k + 1, 1))
                x += c(k, 0) / n; y += c(k, 1) / n; z += c(k, 2) / n
            }
            val twice = sqrt(nx * nx + ny * ny + nz * nz)
            if (twice < 2 * OPENING || abs(nz) < 0.7f * twice) continue
            val under = roomAt(x, y, z, DOWN)
            if (under != one && under != two) continue
            val over = if (under == one) two else one
            if (under != over && under !in below[over]) below[over] += under
        }
        return below
    }

    /** The room at a point, or just in front of a face there. */
    private fun roomAt(x: Float, y: Float, z: Float, n: FloatArray): Int {
        for (d in REACH) {
            val l = world.leaf(x + n[0] * d, y + n[1] * d, z + n[2] * d)
            if (l in leaves.indices && leaves[l] in 0 until rooms) return leaves[l]
        }
        return HaloSection.NO_ROOMS
    }

    /** Add [m]'s faces and edges; [place]: scale, forward, left, up, position of a piece, null for the section itself. */
    private fun put(m: Bsp, place: FloatArray?) {
        val base = verts.size / 3
        fun turn(x: Float, y: Float, z: Float, j: Int) = place!![1 + j] * x + place[4 + j] * y + place[7 + j] * z
        for (i in 0 until m.verts) {
            val x = m.vert(i, 0); val y = m.vert(i, 1); val z = m.vert(i, 2)
            if (place == null) { verts.add(x); verts.add(y); verts.add(z) }
            else for (j in 0..2) verts.add(place[0] * turn(x, y, z, j) + place[10 + j])
        }
        val ns = m.surfaces
        val normals = Array(ns) { s -> m.normal(s).let { n -> if (place == null) n else FloatArray(3) { turn(n[0], n[1], n[2], it) } } }
        val loops = IntArray(64); val corner = IntArray(ns); val corners = Ints()
        val room = IntArray(ns) { s ->
            val n = m.loop(s, loops)
            corner[s] = corners.size
            var x = 0f; var y = 0f; var z = 0f
            for (k in 0 until n) {
                val v = (base + loops[k]) * 3
                corners.add(base + loops[k]); x += verts[v]; y += verts[v + 1]; z += verts[v + 2]
            }
            roomAt(x / n, y / n, z / n, normals[s])
        }
        if (place != null) {
            val count = HashMap<Int, Int>()
            for (r in room) if (r >= 0) count.merge(r, 1, Int::plus)
            val most = count.maxByOrNull { it.value }?.key ?: roomAt(place[10], place[11], place[12], floatArrayOf(0f, 0f, 1f))
            for (s in 0 until ns) if (room[s] < 0) room[s] = most
        }
        fun kind(s: Int) = classes.getOrElse(m.material(s)) { HaloSection.OTHER }
        fun up(s: Int) = (normals[s][2] * 100).toInt().coerceIn(-100, 100)
        for (e in 0 until m.edges) {
            val v0 = m.edge(e, 0); val v1 = m.edge(e, 1); val l = m.edge(e, 4); val r = m.edge(e, 5)
            if (v0 >= m.verts || v1 >= m.verts || ((l >= ns || m.material(l) < 0) && (r >= ns || m.material(r) < 0))) continue
            val a = if (l < ns) l else r; val c = if (r < ns) r else l       // an open edge: the one face twice
            eidx.add(base + v0); eidx.add(base + v1)
            eang.add(if (l < ns && r < ns) {
                val p = normals[l]; val q = normals[r]
                Math.toDegrees(acos((p[0] * q[0] + p[1] * q[1] + p[2] * q[2]).coerceIn(-1f, 1f)).toDouble()).roundToInt()
            } else 180)
            eup.add(up(a)); eup.add(up(c))
            ecl.add(if (l < ns) room[l] else HaloSection.NO_ROOMS); ecl.add(if (r < ns) room[r] else HaloSection.NO_ROOMS)
            emat.add(if (l < ns) kind(l) else HaloSection.INVISIBLE); emat.add(if (r < ns) kind(r) else HaloSection.INVISIBLE)
        }
        for (s in 0 until ns) {
            if (m.material(s) < 0) continue
            val end = if (s + 1 < ns) corner[s + 1] else corners.size
            for (k in corner[s] + 1 until end - 1) {
                tri.add(corners[corner[s]]); tri.add(corners[k]); tri.add(corners[k + 1])
                triUp.add(up(s)); triCl.add(room[s]); triMat.add(kind(s))
            }
        }
    }

    private companion object {
        /** The section tag's data starts this far into its block. */
        const val SBSP = 16
        /** An opening in a floor from this size (square world units, 9 m² each) shows what is under it;
         *  hatches and lift shafts are smaller. */
        const val OPENING = 15f
        val DOWN = floatArrayOf(0f, 0f, -1f)
        /** How far in front of a face to look for the room it is in. */
        val REACH = floatArrayOf(0.02f, 0.1f, 0.3f, 0.8f)

        /** The game's materials by number (the names are on the disc only; the list is the same in
         *  every level): plants, snow, dirt, grass, sand, stone, ice; water; glass. */
        val NATURAL = setOf(17, 18, 19, 20, 25, 26, 47, 48, 49, 50, 51, 52, 100, 101, 102, 103, 170)
        val WATER = setOf(3, 161, 162, 163, 164)
        val GLASS = (107..114).toSet() + 179
        /** The one barrier that is not drawn (in Quarantine Zone), by its shader. */
        const val UNSEEN = 0xE60F049AL

        fun materialClass(material: Int, shader: Long): Int = when {
            shader == UNSEEN -> HaloSection.INVISIBLE
            material in WATER -> HaloSection.WATER
            material in GLASS -> HaloSection.GLASS
            material in NATURAL -> HaloSection.NATURAL
            else -> HaloSection.OTHER
        }
    }
}

/** A collision BSP at [o] in [b], whose addresses count from [base]. */
private class Bsp(private val b: ByteBuffer, o: Int, base: Long) {
    private val start = IntArray(8) { (u32(b, o + it * 8 + 4) - base).toInt() }
    val nodes = b.getInt(o); val surfaces = b.getInt(o + 40); val edges = b.getInt(o + 48); val verts = b.getInt(o + 56)

    fun plane(i: Int, k: Int) = b.getFloat(start[1] + i * 16 + k * 4)
    fun normal(s: Int): FloatArray {
        val p = u16(b, start[5] + s * 8); val sign = if (p and 0x8000 != 0) -1f else 1f
        return FloatArray(3) { sign * plane(p and 0x7FFF, it) }
    }
    /** The surface's collision material; -1: nothing there. */
    fun material(s: Int) = b.getShort(start[5] + s * 8 + 6).toInt()
    fun vert(i: Int, k: Int) = b.getFloat(start[7] + i * 16 + k * 4)
    /** Edge [e]: its two vertices, the next edge for the left and right faces, and those faces. */
    fun edge(e: Int, k: Int) = u16(b, start[6] + e * 12 + k * 2)

    /** The face's corners into [out]; how many. */
    fun loop(s: Int, out: IntArray): Int {
        val first = u16(b, start[5] + s * 8 + 2)
        var e = first; var n = 0
        while (n < out.size) {
            if (edge(e, 4) == s) { out[n++] = edge(e, 0); e = edge(e, 2) } else { out[n++] = edge(e, 1); e = edge(e, 3) }
            if (e == first) break
        }
        return n
    }

    private fun child(o: Int) = u16(b, o) or ((b.get(o + 2).toInt() and 0xFF) shl 16)
    /** The leaf a point is in, or -1. */
    fun leaf(x: Float, y: Float, z: Float): Int {
        var n = 0
        repeat(4096) {
            if (n and 0x800000 != 0) return if (n == 0xFFFFFF) -1 else n and 0x7FFFFF
            val o = start[0] + n * 8; val p = u16(b, o)
            n = child(o + if (plane(p, 0) * x + plane(p, 1) * y + plane(p, 2) * z - plane(p, 3) >= 0) 5 else 2)
        }
        return -1
    }
}

/** The shapes of a machine worth showing on the map, from its collision model [b], at [base]. */
private class Halo2Shapes(private val b: ByteBuffer, private val base: Long) {
    private fun at(o: Int): Int = (u32(b, o + 4) - base).toInt()

    /** [place]: where a part is, for which way up it stands. */
    fun build(place: (Int) -> FloatArray?): List<Pair<Int, HaloShape>> {
        val out = ArrayList<Pair<Int, HaloShape>>()
        val regions = at(0x1C)
        for (r in 0 until b.getInt(0x1C).coerceIn(0, 16)) {
            val o = regions + r * 12
            if (b.getInt(o + 4) < 1) continue
            val first = at(o + 4)                            // whole; the others are damaged ones
            val parts = at(first + 4)
            for (i in 0 until b.getInt(first + 4).coerceIn(0, 64)) {
                val part = b.getShort(parts + i * 68).toInt()
                val m = Bsp(b, parts + i * 68 + 4, base)
                val turn = place(part) ?: continue
                /* Something huge is scenery that moves (Cairo's gun): no map of it. */
                if (m.verts == 0 || (0 until m.verts).run { maxOf { m.vert(it, 2) } - minOf { m.vert(it, 2) } } > TALLEST) return emptyList()
                shape(m, turn)?.let { out += part to it }
            }
        }
        return out
    }

    private fun shape(m: Bsp, turn: FloatArray): HaloShape? {
        val lines = Ints(); val walls = Ints(); val floors = Ints(); val loop = IntArray(64)
        val normals = Array(m.surfaces) { m.normal(it) }
        val up = FloatArray(m.surfaces) { s -> (0..2).map { normals[s][it] * turn[3 + 3 * it] }.sum() }
        fun there(s: Int) = s < m.surfaces && m.material(s) >= 0
        val area = HashMap<Int, Float>()                     // of floor, by height
        for (s in 0 until m.surfaces) {
            if (!there(s) || up[s] < CEILING) continue
            val n = m.loop(s, loop)
            for (k in 1 until n - 1) {
                val list = if (up[s] > FLOOR) floors else walls
                list.add(loop[0]); list.add(loop[k]); list.add(loop[k + 1])
                if (up[s] <= FLOOR) continue
                fun d(i: Int, a: Int) = m.vert(loop[i], a) - m.vert(loop[0], a)
                val x = d(k, 1) * d(k + 1, 2) - d(k, 2) * d(k + 1, 1)
                val y = d(k, 2) * d(k + 1, 0) - d(k, 0) * d(k + 1, 2)
                val z = d(k, 0) * d(k + 1, 1) - d(k, 1) * d(k + 1, 0)
                area.merge((m.vert(loop[0], 2) * 4).roundToInt(), sqrt(x * x + y * y + z * z) / 2, Float::plus)
            }
        }
        val main = area.maxByOrNull { it.value } ?: return null
        if (area.values.sum() < SMALLEST) return null
        for (e in 0 until m.edges) {
            val l = m.edge(e, 4); val r = m.edge(e, 5)
            if (!there(l) && !there(r)) continue
            if ((!there(l) || up[l] < CEILING) && (!there(r) || up[r] < CEILING)) continue
            if (there(l) && there(r) && (0..2).map { normals[l][it] * normals[r][it] }.sum() > FLAT) continue
            lines.add(m.edge(e, 0)); lines.add(m.edge(e, 1))
        }
        return HaloShape(FloatArray(m.verts * 3) { m.vert(it / 3, it % 3) }, lines.toArray(), walls.toArray(), floors.toArray(), main.key / 4f)
    }

    private companion object {
        /** Square world units of floor from which it is something to stand on: 2 m by 9 m, or so. */
        const val SMALLEST = 2f
        const val TALLEST = 15f
        /** As the section's faces and edges are chosen (HaloCompanion.buildScene): no ceilings, no edges under 30 degrees. */
        const val CEILING = -0.7f; const val FLOOR = 0.7f; const val FLAT = 0.866f
    }
}

internal class Ints {
    private var a = IntArray(4096); var size = 0; private set
    fun add(v: Int) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
    operator fun get(i: Int) = a[i]
    fun toArray(): IntArray = a.copyOf(size)
}

internal class Floats {
    private var a = FloatArray(4096); var size = 0; private set
    fun add(v: Float) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
    operator fun get(i: Int) = a[i]
    fun toArray(): FloatArray = a.copyOf(size)
}
