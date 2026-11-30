package ro.ioanpop.ndimonitor

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Finds NDI sources on one specific machine, without multicast:
 *  1. unicast DNS-SD query (_ndi._tcp.local) sent straight to IP:5353
 *  2. TCP probe of the NDI source ports (5961…5980)
 */
object ManualProbe {

    data class Result(
        val ip: String,
        val named: List<Pair<String, Int>>,   // NDI name -> port
        val openPorts: List<Int>,
        val mdnsAnswered: Boolean
    )

    private val pool = Executors.newFixedThreadPool(12)

    fun probe(ip: String): Result {
        val portsFuture = pool.submit(Callable { scanPorts(ip) })
        var mdnsOk = false
        val named = try {
            val r = queryMdns(ip); mdnsOk = r.second; r.first
        } catch (_: Throwable) { emptyList() }
        val ports = try { portsFuture.get(4, TimeUnit.SECONDS) } catch (_: Throwable) { emptyList() }
        return Result(ip, named, ports, mdnsOk)
    }

    // ---------------- TCP ----------------

    private fun scanPorts(ip: String): List<Int> {
        val futures = (5961..5980).map { port ->
            pool.submit(Callable {
                try {
                    Socket().use { s -> s.connect(InetSocketAddress(ip, port), 700); port }
                } catch (_: Throwable) { -1 }
            })
        }
        return futures.mapNotNull { f ->
            try { f.get(3, TimeUnit.SECONDS).takeIf { it > 0 } } catch (_: Throwable) { null }
        }
    }

    // ---------------- unicast mDNS ----------------

    private val SERVICE = listOf("_ndi", "_tcp", "local")
    private const val T_A = 1
    private const val T_PTR = 12
    private const val T_SRV = 33

    /** Returns (name -> port list, whether anything answered). */
    private fun queryMdns(ip: String): Pair<List<Pair<String, Int>>, Boolean> {
        val addr = InetAddress.getByName(ip)
        val instances = LinkedHashSet<List<String>>()
        val ports = HashMap<List<String>, Int>()
        var answered = false

        DatagramSocket().use { sock ->
            sock.soTimeout = 250
            fun ask(questions: List<Pair<List<String>, Int>>, waitMs: Long) {
                val q = buildQuery(questions)
                // send twice: UDP may drop
                sock.send(DatagramPacket(q, q.size, addr, 5353))
                val deadline = System.currentTimeMillis() + waitMs
                var resent = false
                val buf = ByteArray(9000)
                while (System.currentTimeMillis() < deadline) {
                    if (!resent && System.currentTimeMillis() > deadline - waitMs / 2) {
                        sock.send(DatagramPacket(q, q.size, addr, 5353)); resent = true
                    }
                    val p = DatagramPacket(buf, buf.size)
                    try { sock.receive(p) } catch (_: SocketTimeoutException) { continue }
                    if (p.address != addr) continue
                    answered = true
                    try { parse(buf.copyOf(p.length), instances, ports) } catch (_: Throwable) {}
                }
            }

            ask(listOf(SERVICE to T_PTR), 1200)
            val missing = instances.filter { ports[it] == null }
            if (missing.isNotEmpty()) ask(missing.map { it to T_SRV }, 900)
        }
        return instances.map { (it.firstOrNull() ?: "?") to (ports[it] ?: 0) } to answered
    }

    private fun buildQuery(questions: List<Pair<List<String>, Int>>): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write((v shr 8) and 0xff); out.write(v and 0xff) }
        u16(Random.nextInt(1, 0xffff)) // id (legacy unicast query)
        u16(0)                          // flags
        u16(questions.size); u16(0); u16(0); u16(0)
        for ((labels, type) in questions) {
            for (l in labels) {
                val b = l.toByteArray(Charsets.UTF_8)
                out.write(b.size); out.write(b)
            }
            out.write(0)
            u16(type)
            u16(0x8001) // IN + "unicast response" bit
        }
        return out.toByteArray()
    }

    private class Reader(val b: ByteArray) {
        fun u8(p: Int) = b[p].toInt() and 0xff
        fun u16(p: Int) = (u8(p) shl 8) or u8(p + 1)
        fun name(start: Int): Pair<List<String>, Int> {
            val labels = ArrayList<String>()
            var p = start
            var end = -1
            var jumps = 0
            while (true) {
                val len = u8(p)
                if (len == 0) { p += 1; break }
                if (len and 0xC0 == 0xC0) {
                    if (end < 0) end = p + 2
                    p = ((len and 0x3F) shl 8) or u8(p + 1)
                    if (++jumps > 30) break
                    continue
                }
                labels.add(String(b, p + 1, len, Charsets.UTF_8))
                p += 1 + len
            }
            return labels to (if (end >= 0) end else p)
        }
    }

    private fun sameName(a: List<String>, b: List<String>) =
        a.size == b.size && a.indices.all { a[it].equals(b[it], ignoreCase = true) }

    private fun parse(b: ByteArray, instances: MutableSet<List<String>>, ports: MutableMap<List<String>, Int>) {
        val r = Reader(b)
        val qd = r.u16(4)
        val total = r.u16(6) + r.u16(8) + r.u16(10)
        var p = 12
        repeat(qd) { p = r.name(p).second + 4 }
        repeat(total) {
            val (owner, after) = r.name(p)
            val type = r.u16(after)
            val rdLen = r.u16(after + 8)
            val rd = after + 10
            when (type) {
                T_PTR -> if (sameName(owner, SERVICE)) {
                    val inst = r.name(rd).first
                    if (inst.size >= 4) instances.add(inst)
                }
                T_SRV -> if (owner.size >= 4 && sameName(owner.takeLast(3), SERVICE)) {
                    instances.add(owner)
                    ports[owner] = r.u16(rd + 4)
                }
                T_A -> {}
            }
            p = rd + rdLen
        }
    }
}
