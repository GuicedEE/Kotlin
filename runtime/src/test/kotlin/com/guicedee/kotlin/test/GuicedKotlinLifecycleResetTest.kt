package com.guicedee.kotlin.test

import com.guicedee.client.IGuiceContext
import com.guicedee.kotlin.GuicedCoroutines
import com.guicedee.modules.services.jsonrepresentation.IJsonRepresentation
import io.vertx.core.Future
import io.vertx.core.Vertx
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Same-process reset evidence for the Kotlin entry points (GuicedEE/Services#172): generation A runs coroutine
 * work and leaves a call suspended, `destroy()` cancels it, and generation B gets a fresh coroutine runtime and a
 * fresh Kotlin Jackson module on the shared mapper. This drives the real context lifecycle, not an isolated injector.
 */
class GuicedKotlinLifecycleResetTest {
    private val previous = HashMap<String, String?>()

    @BeforeEach
    fun spiDiscovery() {
        previous["GUICEDEE_DISCOVERY_MODE"] = System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi")
        IGuiceContext.instance().destroy()
    }

    @AfterEach
    fun cleanUp() {
        try { IGuiceContext.instance().destroy() } finally {
            previous.forEach { (key, value) -> if (value == null) System.clearProperty(key) else System.setProperty(key, value) }
        }
    }

    private fun start(): IGuiceContext {
        val context = IGuiceContext.instance()
        context.inject()
        await(context.loadingFinished)
        return context
    }

    private fun <T> await(future: Future<T>): T =
        future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS)

    private fun kotlinModuleActive(): Boolean = try {
        IJsonRepresentation.getObjectMapper().readValue("""{"name":"Ada"}""", Payload::class.java) == Payload("Ada")
    } catch (failure: Exception) { false }

    @Test
    fun `destroy cancels suspended work and generation B gets a fresh runtime and Kotlin module`() {
        // GuicedCoroutinesTest builds isolated injectors outside any generation, which makes the Kotlin module part of
        // the caller's baseline in a shared JVM. Compare mapper identity rather than assuming a pristine baseline.
        val baseline = IJsonRepresentation.getObjectMapper()

        // ---- generation A
        val contextA = start()
        val runtimeA = IGuiceContext.get(GuicedCoroutines::class.java)
        val vertxA = IGuiceContext.get(Vertx::class.java)
        val mapperA = IJsonRepresentation.getObjectMapper()
        assertNotSame(baseline, mapperA, "A runs on a mapper derived for its generation")
        assertTrue(kotlinModuleActive(), "A registers the Kotlin Jackson module")
        assertEquals("a", await(runtimeA.future { delay(5); "a" }))
        val started = CompletableFuture<Void>()
        val suspended = runtimeA.future<String> { started.complete(null); awaitCancellation() }
        started.get(10, TimeUnit.SECONDS)

        contextA.destroy()

        // A's Vert.x is closed, so inspect the completed Future directly instead of attaching a listener to it.
        assertTrue(suspended.isComplete, "destroy completes the suspended call")
        assertTrue(suspended.cause() is CancellationException, suspended.cause().toString())
        assertThrows(IllegalStateException::class.java) { runtimeA.future { "late" } }
        assertSame(baseline, IJsonRepresentation.getObjectMapper(), "destroy releases A's mapper and restores the caller's")

        // ---- generation B
        val contextB = start()
        val runtimeB = IGuiceContext.get(GuicedCoroutines::class.java)
        assertNotSame(runtimeA, runtimeB, "B owns a new coroutine runtime")
        assertNotSame(vertxA, IGuiceContext.get(Vertx::class.java), "B runs on its own Vert.x")
        val mapperB = IJsonRepresentation.getObjectMapper()
        assertNotSame(baseline, mapperB)
        assertNotSame(mapperA, mapperB, "B does not reuse A's mapper")
        assertTrue(kotlinModuleActive(), "B registers its own Kotlin Jackson module")
        assertEquals("b", await(runtimeB.future { delay(5); "b" }))
        assertThrows(IllegalStateException::class.java) { runtimeA.future { "still closed" } }

        contextB.destroy()
        assertSame(baseline, IJsonRepresentation.getObjectMapper())
        assertThrows(IllegalStateException::class.java) { runtimeB.future { "closed" } }
    }

    @Test
    fun `destroy with no suspended work and a repeated destroy are clean`() {
        val context = start()
        val runtime = IGuiceContext.get(GuicedCoroutines::class.java)
        assertEquals(1, await(runtime.future { 1 }))
        context.destroy()
        context.destroy()
        // A later generation starts and stops cleanly after the repeated destroy.
        val next = start()
        assertEquals(2, await(IGuiceContext.get(GuicedCoroutines::class.java).future { 2 }))
        next.destroy()
    }
}
