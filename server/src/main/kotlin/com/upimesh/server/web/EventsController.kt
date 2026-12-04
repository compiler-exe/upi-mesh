package com.upimesh.server.web

import com.upimesh.server.core.EventBus
import com.upimesh.server.core.MeshEvent
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.springframework.http.MediaType
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Live event stream for the website (Server-Sent Events). In the browser:
 *
 *   const es = new EventSource("http://localhost:8080/api/events");
 *   es.onmessage = (m) => { const e = JSON.parse(m.data); console.log(e.type, e.message, e.data); };
 *
 * The browser reconnects by itself and sends Last-Event-ID, so missed events are replayed.
 */
@RestController
@RequestMapping("/api/events")
@Tag(name = "6. Live events", description = "Server-Sent Events: payments created, hops, uploads, settlements")
class EventsController(private val bus: EventBus) {

    private val emitters = CopyOnWriteArrayList<SseEmitter>()
    private var subscription: AutoCloseable? = null

    @PostConstruct
    fun start() {
        subscription = bus.subscribe { e -> broadcast(e) }
    }

    @PreDestroy
    fun stop() {
        subscription?.close()
        emitters.forEach { it.complete() }
    }

    @GetMapping(produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    @Operation(summary = "Open the live stream (text/event-stream). Each message's data is one MeshEvent as JSON.")
    fun stream(
        @RequestHeader("Last-Event-ID", required = false) lastEventId: String?,
        @RequestParam(required = false) after: Long?,
    ): SseEmitter {
        val emitter = SseEmitter(0L) // never time out; the browser keeps it open
        emitters.add(emitter)
        emitter.onCompletion { emitters.remove(emitter) }
        emitter.onTimeout { emitters.remove(emitter) }
        emitter.onError { emitters.remove(emitter) }

        val since = after ?: lastEventId?.toLongOrNull() ?: Long.MAX_VALUE
        if (since != Long.MAX_VALUE) bus.recent(since).forEach { send(emitter, it) }
        try {
            emitter.send(SseEmitter.event().comment("connected"))
        } catch (e: Exception) {
            emitters.remove(emitter)
        }
        return emitter
    }

    @GetMapping("/recent")
    @Operation(summary = "Recent events as a plain JSON list (for pages that poll instead of streaming)")
    fun recent(@RequestParam(defaultValue = "0") after: Long, @RequestParam(defaultValue = "100") limit: Int): List<MeshEvent> =
        bus.recent(after, limit.coerceIn(1, 500))

    /** A comment every 15 s keeps proxies and browsers from closing an idle stream. */
    @Scheduled(fixedRate = 15_000)
    fun heartbeat() {
        for (e in emitters) {
            try { e.send(SseEmitter.event().comment("ping")) } catch (ex: Exception) { emitters.remove(e) }
        }
    }

    private fun broadcast(e: MeshEvent) {
        for (emitter in emitters) send(emitter, e)
    }

    private fun send(emitter: SseEmitter, e: MeshEvent) {
        try {
            emitter.send(SseEmitter.event().id(e.id.toString()).data(e, MediaType.APPLICATION_JSON))
        } catch (ex: Exception) {
            emitters.remove(emitter)
        }
    }
}
