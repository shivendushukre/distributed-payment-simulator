package com.paymentsimulator.payment_service.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Carries a trace across the outbox. capture() runs inside the HTTP request and stores the
 * trace context as text; inChildSpan() runs later on the relay's scheduler thread and
 * continues that same trace. Without this, the consumer's spans land in a separate trace.
 *
 * Tracer and Propagator are optional (ObjectProvider), so the app still works when tracing
 * is disabled, for example in @SpringBootTest, where exporters are off by default.
 */
@Component
public class OutboxTraceContext {

    private final ObjectProvider<Tracer> tracerProvider;
    private final ObjectProvider<Propagator> propagatorProvider;

    public OutboxTraceContext(ObjectProvider<Tracer> tracerProvider,
                              ObjectProvider<Propagator> propagatorProvider) {
        this.tracerProvider = tracerProvider;
        this.propagatorProvider = propagatorProvider;
    }

    /** Current trace context as "key=value" lines (W3C traceparent/tracestate), or null. */
    public String capture() {
        Tracer tracer = tracerProvider.getIfAvailable();
        Propagator propagator = propagatorProvider.getIfAvailable();
        if (tracer == null || propagator == null) {
            return null;
        }
        TraceContext current = tracer.currentTraceContext().context();
        if (current == null) {
            return null;
        }
        Map<String, String> carrier = new LinkedHashMap<>();
        propagator.inject(current, carrier, (c, key, value) -> {
            if (c != null) {
                c.put(key, value);
            }
        });
        if (carrier.isEmpty()) {
            return null;
        }
        return carrier.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("\n"));
    }

    /**
     * Runs the action inside a span that is a child of the captured trace. Anything the
     * action does (like the RabbitTemplate publish) becomes a child of this span, so the
     * original trace id travels in the message headers to the consumer.
     */
    public <T> T inChildSpan(String capturedContext, String spanName,
                             Map<String, String> tags, Supplier<T> action) {
        Tracer tracer = tracerProvider.getIfAvailable();
        Propagator propagator = propagatorProvider.getIfAvailable();
        if (tracer == null || propagator == null) {
            return action.get();
        }

        Span span = propagator.extract(parse(capturedContext), (carrier, key) -> carrier.get(key))
                .name(spanName)
                .kind(Span.Kind.PRODUCER)
                .start();
        tags.forEach((k, v) -> span.tag(k, v));

        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            return action.get();
        } catch (RuntimeException e) {
            span.error(e);
            throw e;
        } finally {
            span.end();
        }
    }

    private static Map<String, String> parse(String captured) {
        Map<String, String> carrier = new HashMap<>();
        if (captured == null || captured.isBlank()) {
            return carrier;
        }
        for (String line : captured.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                carrier.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        return carrier;
    }
}