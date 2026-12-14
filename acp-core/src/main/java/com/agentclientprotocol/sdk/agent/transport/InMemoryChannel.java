/*
 * Copyright 2025-2026 the original author or authors.
 */

package com.agentclientprotocol.sdk.agent.transport;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.agentclientprotocol.sdk.util.VirtualThreads;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * One direction of an {@link InMemoryTransportPair}: the messages one side sends, delivered to
 * the other side's single subscriber in the order they were accepted, on a delivery thread of
 * the channel's own.
 *
 * <p>
 * Several threads send at once, and none of them delivers: once the receiver has subscribed, a
 * send hands the message to the delivery executor, which runs one task at a time in the order
 * given, and returns. So the receiver never runs on a sender's thread, never sees state a sender
 * left on its thread, and no sender waits for it, including a receiver that sends from inside a
 * delivery. Before the receiver subscribes, a send only buffers the message in the sink, where
 * nothing runs; the receiver subscribes on the delivery thread, and the buffer is delivered
 * there. Closing goes the same way: every message accepted before the close is delivered, then
 * the subscriber's flux completes, and a send after the close is refused.
 * </p>
 *
 * <p>
 * The delivery thread is a daemon thread started by the subscription, or by a send after it
 * ended idle; it inherits no {@link InheritableThreadLocal} from the thread that started it. It
 * ends when idle for
 * {@link #IDLE_SECONDS} seconds, or once the channel is closed and the subscriber has been told,
 * so a channel holds no thread before its receiver subscribes, while nothing is sent, or after
 * its end. The executor is not
 * a Reactor {@code Scheduler}, so a schedule hook that copies the scheduling thread's state
 * ({@code Schedulers.onScheduleHook}) cannot carry a sender's state across the hand-over.
 * </p>
 *
 * @param <T> the message type
 * @author Mark Pollack
 */
final class InMemoryChannel<T> {

	private static final Logger logger = LoggerFactory.getLogger(InMemoryChannel.class);

	/** How long an idle delivery thread is kept before it ends. */
	static final long IDLE_SECONDS = 10;

	private final Sinks.Many<T> sink = Sinks.many().unicast().onBackpressureBuffer();

	/** Runs one task at a time, in the order given: the only thread that emits to the sink. */
	private final ExecutorService delivery;

	/**
	 * Guards accepting a message, the close and the subscription against each other, and so
	 * orders the emissions made before the subscription.
	 */
	private final Object acceptLock = new Object();

	private volatile boolean closed;

	private boolean subscribed;

	/**
	 * A channel that delivers on a daemon thread of the given name, whose context class loader is
	 * the one of the thread that creates the channel: the application's, where the pair is made,
	 * not that of whichever thread later starts the delivery thread. Code in a handler, and
	 * framework context propagation that copies the class loader to a handler thread, then find the
	 * application's classes and services ({@code ServiceLoader}, CDI) as they would on its own
	 * threads. A class loader belongs to the application, not to a request, so this carries no
	 * request's state.
	 * @param threadName the name of the delivery thread, as thread dumps show it
	 */
	InMemoryChannel(String threadName) {
		this(deliveryExecutor(threadName, Thread.currentThread().getContextClassLoader()));
	}

	/**
	 * A channel that delivers with the given executor, which must run one task at a time in the
	 * order given, as tests do on their own.
	 * @param delivery the delivery executor, shut down by the channel at its end
	 */
	InMemoryChannel(ExecutorService delivery) {
		this.delivery = delivery;
	}

	private static ExecutorService deliveryExecutor(String threadName, @Nullable ClassLoader classLoader) {
		// No core thread: the one thread starts with a task and ends when idle.
		return new ThreadPoolExecutor(0, 1, IDLE_SECONDS, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
				deliveryThreads(threadName, classLoader));
	}

	/**
	 * Makes the delivery threads: virtual threads on JDK 21 and later, else daemon threads, of the
	 * given name, that inherit no
	 * {@link InheritableThreadLocal}. A delivery thread is created on whichever thread subscribes
	 * or sends after an idle spell, and must not carry that thread's inheritable state into every
	 * later delivery, nor into the handler threads created from it.
	 * @param threadName the name of the threads
	 * @param classLoader their context class loader
	 * @return the thread factory
	 */
	static ThreadFactory deliveryThreads(String threadName, @Nullable ClassLoader classLoader) {
		ThreadFactory threads = VirtualThreads.isolatedFactoryOrDaemon(threadName);
		return task -> {
			Thread thread = threads.newThread(task);
			thread.setContextClassLoader(classLoader);
			return thread;
		};
	}

	/**
	 * Subscribes the receiving side, once, on the delivery thread: the subscriber's pipeline is
	 * given the flux of messages, which completes after the close, and subscribes to it there.
	 * @param subscriber subscribes to the flux; a second subscription to it is refused, and
	 * after the close a second call is not allowed
	 */
	void subscribe(Consumer<Flux<T>> subscriber) {
		synchronized (this.acceptLock) {
			this.subscribed = true;
			this.delivery.execute(() -> deliver(() -> subscriber.accept(this.sink.asFlux())));
			if (this.closed) {
				this.delivery.shutdown();
			}
		}
	}

	/**
	 * Hands a message to the delivery thread, or buffers it until the receiver subscribes.
	 * @param message the message
	 * @return {@code true} if the message was accepted and will be delivered before the flux
	 * completes; {@code false} if the channel is closed
	 */
	boolean send(T message) {
		synchronized (this.acceptLock) {
			if (this.closed) {
				return false;
			}
			if (this.subscribed) {
				this.delivery.execute(() -> deliver(() -> emit(message)));
			}
			else {
				emit(message); // only buffered: there is no subscriber to run yet
			}
			return true;
		}
	}

	/**
	 * Closes the channel: the messages already accepted are still delivered, then the flux
	 * completes, and the delivery thread ends once the subscriber, if there is one yet, has been
	 * told. Later calls do nothing.
	 */
	void close() {
		synchronized (this.acceptLock) {
			if (this.closed) {
				return;
			}
			this.closed = true;
			if (this.subscribed) {
				this.delivery.execute(() -> deliver(this::complete));
				this.delivery.shutdown();
			}
			else {
				// Only buffered; the subscription, still to come, shuts the executor down.
				complete();
			}
		}
	}

	/**
	 * Whether the channel is closed.
	 * @return {@code true} once {@link #close()} ran
	 */
	boolean isClosed() {
		return this.closed;
	}

	/** Called by one thread at a time: under the accept lock or on the delivery thread. */
	private void emit(T message) {
		// Fails only once the subscriber has cancelled: nobody is left to deliver to.
		Sinks.EmitResult result = this.sink.tryEmitNext(message);
		if (result.isFailure()) {
			logger.debug("Dropped a message on a channel nobody reads: {}", result);
		}
	}

	private void complete() {
		this.sink.tryEmitComplete();
	}

	/** Keeps the delivery thread for the next task, whatever the receiver throws. */
	private static void deliver(Runnable task) {
		try {
			task.run();
		}
		catch (RuntimeException ex) {
			logger.warn("In-memory ACP delivery failed: {}", ex.toString(), ex);
		}
	}

}
