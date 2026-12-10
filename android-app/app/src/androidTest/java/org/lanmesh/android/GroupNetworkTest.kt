package org.lanmesh.android

import android.content.*
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Counts actual native TCP dials; only the route notifications are simulated. */
@RunWith(AndroidJUnit4::class)
class GroupNetworkTest {
    private class Proxy(port: Int) : AutoCloseable {
        private val listener = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        private val clients = ConcurrentHashMap.newKeySet<Socket>()
        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val address = "127.0.0.1:${listener.localPort}"
        val attempts = AtomicInteger()

        init {
            scope.launch {
                while (isActive) {
                    val client = try { listener.accept() } catch (_: java.io.IOException) { break }
                    clients.add(client)
                    attempts.incrementAndGet()
                    launch {
                        try {
                            Socket("10.0.2.2", port).use { relay ->
                                coroutineScope {
                                    launch { pump(client, relay) }
                                    pump(relay, client)
                                }
                            }
                        } finally { clients.remove(client); client.close() }
                    }
                }
            }
        }

        private fun pump(source: Socket, target: Socket) {
            try { source.getInputStream().copyTo(target.getOutputStream()) }
            catch (_: java.io.IOException) { }
            finally { source.close(); target.close() }
        }

        fun drop() = clients.forEach { it.close() }
        override fun close() { listener.close(); drop(); scope.cancel() }
    }

    @Test fun stableKnownNetworksControlNativeDials() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("isolatedEmulator") == "yes" && android.os.Build.HARDWARE in setOf("goldfish", "ranchu"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val serviceReady = CompletableFuture<MeshService>()
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                serviceReady.complete((binder as MeshService.LocalBinder).service)
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        context.bindService(Intent(context, MeshService::class.java), binding, Context.BIND_AUTO_CREATE)
        val service = serviceReady.get(15, TimeUnit.SECONDS)
        val a = UUID.fromString(args.getString("groupA"))
        val b = UUID.fromString(args.getString("groupB"))
        val office = NetworkRoute(10, "Wi-Fi", "wifi:office")
        val mobile = NetworkRoute(11, "移动网络", null)
        val home = NetworkRoute(12, "Wi-Fi", "wifi:home")
        suspend fun route(next: NetworkRoute) = withContext(Dispatchers.Main) { repeat(5) { service.networkChanged(next) } }
        suspend fun until(check: () -> Boolean) = withTimeout(12_000) { while (!check()) delay(50) }
        try {
            Proxy(args.getString("portA")!!.toInt()).use { alpha ->
                Proxy(args.getString("portB")!!.toInt()).use { beta ->
                    route(office)
                    withContext(Dispatchers.Main) { service.join(FoundRelay(a, "Office", alpha.address)) }
                    until { service.groups.value[a]?.config?.networks == setOf(office.identity) }
                    route(home)
                    withContext(Dispatchers.Main) { service.join(FoundRelay(b, "Home", beta.address)) }
                    until { service.groups.value[b]?.config?.networks == setOf(home.identity) }
                    assertTrue(service.groups.value.getValue(a).online)
                    route(mobile)
                    alpha.drop()
                    beta.drop()
                    until { listOf(a, b).all { service.groups.value[it]?.waitingForNetwork == true } }
                    delay(2200)
                    assertEquals(1, alpha.attempts.get())
                    assertEquals(1, beta.attempts.get())
                    route(home)
                    until { service.groups.value[b]?.online == true }
                    assertEquals(1, alpha.attempts.get())
                    assertEquals(2, beta.attempts.get())
                    route(office)
                    until { service.groups.value[a]?.online == true }
                    assertEquals(2, alpha.attempts.get())
                    assertEquals(2, beta.attempts.get())
                    route(home)
                    alpha.drop()
                    until { service.groups.value[a]?.waitingForNetwork == true }
                    withContext(Dispatchers.Main) { service.retry(a) }
                    until { service.groups.value[a]?.config?.networks?.size == 2 }
                    route(NetworkRoute(13, "Wi-Fi", null))
                    alpha.drop()
                    until { service.groups.value[a]?.waitingForNetwork == true }
                    withContext(Dispatchers.Main) { service.retry(a) }
                    until { service.groups.value[a]?.online == true }
                    assertEquals(2, service.groups.value.getValue(a).config.networks.size)
                }
            }
        } finally {
            withContext(Dispatchers.Main) { service.leave(a); service.leave(b) }
            context.unbindService(binding)
        }
    }
}
