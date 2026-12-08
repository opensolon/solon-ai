/*
 * Copyright 2026-2026 the original author or authors.
 */

package io.modelcontextprotocol.modern.client;

import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.ListToolsResult;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.ToolParamHeaderAnnotations;
import io.modelcontextprotocol.modern.ToolParamHeaderAnnotations.Annotation;
import io.modelcontextprotocol.modern.ToolParamHeaderAnnotations.Type;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The tools a client has listed. Thread-safe.
 * <p>
 * It keeps the client's last listing of all tools for its {@code ttlMs}, so that
 * {@code listTools()} can return it without asking the server again. A client stands for
 * one identity, so a private listing is kept as well.
 * <p>
 * When the transport mirrors tool params, it also keeps the definition of every tool it
 * has seen, so that a {@code tools/call} by name can mirror the arguments the tool
 * annotates with {@code x-mcp-header} into {@code Mcp-Param-{Name}} headers. A valid
 * definition is used for as long as it is kept, whatever its {@code ttlMs}: the
 * definition only shapes headers, and a server rejects stale headers with {@code -32020}
 * before running the tool, which makes the caller list the tools again. A definition with
 * invalid annotations is listed again once its {@code ttlMs} has passed, so a tool the
 * server has fixed becomes callable. Such tools are left out of every listing.
 */
final class ToolCatalog {

	private static final Logger logger = LoggerFactory.getLogger(ToolCatalog.class);

	// The generation grows with every invalidation and every full listing, so a listing
	// that started before either doesn't replace what they left.
	private final AtomicReference<State> state = new AtomicReference<>(
			new State(0, Collections.<String, Entry>emptyMap(), null));

	private final boolean mirrorsToolParams;

	private final int maxPages;

	/**
	 * @param mirrorsToolParams whether the transport mirrors tool params, so definitions
	 * are kept for headers
	 * @param maxPages the most pages a full listing reads
	 */
	ToolCatalog(boolean mirrorsToolParams, int maxPages) {
		this.mirrorsToolParams = mirrorsToolParams;
		this.maxPages = maxPages;
	}

	/**
	 * Whether the transport mirrors tool params into headers.
	 */
	boolean mirrorsToolParams() {
		return this.mirrorsToolParams;
	}

	/**
	 * Keeps the definitions of one page and returns the page without the tools whose
	 * annotations are invalid, which are logged. Definitions of other pages are kept as
	 * they are. Without param mirroring the page is returned as it is.
	 */
	ListToolsResult accept(ListToolsResult page) {
		if (!this.mirrorsToolParams) {
			return page;
		}
		Map<String, Entry> pageEntries = entries(page);
		Map<String, Entry> previous = this.state.getAndUpdate(current -> {
			Map<String, Entry> merged = new LinkedHashMap<>(current.entries());
			merged.putAll(pageEntries);
			return new State(current.generation(), Collections.unmodifiableMap(merged), current.listing());
		}).entries();
		pageEntries.forEach((name, entry) -> warnIfNewlyInvalid(previous.get(name), entry));
		return withoutInvalid(page, pageEntries);
	}

	/**
	 * Drops the kept listing and every definition, so the next listing and the next call
	 * by name ask the server again.
	 */
	void invalidate() {
		this.state
			.updateAndGet(current -> new State(current.generation() + 1, Collections.<String, Entry>emptyMap(), null));
	}

	/**
	 * The kept listing of all tools, or {@code null} if there is none or its
	 * {@code ttlMs} has passed.
	 */
	@Nullable ListToolsResult listing() {
		Listing listing = this.state.get().listing();
		return listing != null && listing.isFresh() ? listing.result() : null;
	}

	/**
	 * Lists all tools and keeps the result, as one listing.
	 * @param lister lists the page at a cursor, {@code null} for the first page; the
	 * pages are taken as the server sent them
	 * @throws McpInvalidResultException if the listing doesn't end within
	 * {@code maxPages} pages
	 */
	Mono<ListToolsResult> listAll(Function<String, Mono<ListToolsResult>> lister) {
		return listAllEntries(lister).map(Listed::result);
	}

	/**
	 * The annotations of the tool named {@code name}, from the catalog, or after listing
	 * all tools if the tool isn't known or its invalid definition is stale. Fails with
	 * {@link IllegalArgumentException} if the server doesn't list the tool or its
	 * annotations are invalid.
	 * @param lister lists the page at a cursor, {@code null} for the first page
	 */
	Mono<List<Annotation>> annotations(String name, Function<String, Mono<ListToolsResult>> lister) {
		return Mono.defer(() -> {
			Entry entry = this.state.get().entries().get(name);
			if (entry != null && (entry.problem() == null || entry.isFresh())) {
				return Mono.just(entry.annotations());
			}
			return refreshed(name, lister);
		});
	}

	/**
	 * The annotations of the tool named {@code name} after listing all tools, as
	 * {@link #annotations}.
	 */
	Mono<List<Annotation>> refreshed(String name, Function<String, Mono<ListToolsResult>> lister) {
		return listAllEntries(lister).map(listed -> {
			Entry entry = listed.entries().get(name);
			if (entry == null) {
				// Without a definition the client can't know which arguments the server
				// expects as headers.
				throw new IllegalArgumentException("Tool '" + name
						+ "' isn't listed by the server, so it can't be called by name over this transport");
			}
			return entry.annotations();
		});
	}

	/**
	 * The valid annotations of a tool the caller supplied.
	 * @throws IllegalArgumentException if any annotation is invalid
	 */
	static List<Annotation> annotations(Tool tool) {
		return Entry.of(tool, 0).annotations();
	}

	/**
	 * The {@code Mcp-Param-{Name}} values, keyed by {@code {Name}} and not encoded, for
	 * the {@code arguments} of a {@code tools/call}'s params.
	 */
	static Map<String, String> paramHeaders(List<Annotation> annotations, Map<String, Object> params) {
		if (annotations.isEmpty()) {
			return Collections.emptyMap();
		}
		Object arguments = params.get("arguments");
		Map<String, String> headers = new LinkedHashMap<>();
		for (Annotation annotation : annotations) {
			Object value = resolve(arguments, annotation.path());
			// No value means no header. An object or array can't be mirrored; the
			// server's input schema validation reports it.
			if (value == null || value instanceof Map<?, ?> || value instanceof List<?>) {
				continue;
			}
			headers.put(annotation.name(), headerValue(annotation.type(), value));
		}
		return Collections.unmodifiableMap(headers);
	}

	private Mono<Listed> listAllEntries(Function<String, Mono<ListToolsResult>> lister) {
		return Mono.defer(() -> {
			long generation = this.state.get().generation();
			return Listings.pages(McpSchema.METHOD_TOOLS_LIST, lister, ListToolsResult::nextCursor, this.maxPages)
				.map(pages -> {
					Map<String, Entry> listed = new LinkedHashMap<>();
					List<ListToolsResult> returned = new ArrayList<>();
					for (ListToolsResult page : pages) {
						Map<String, Entry> pageEntries = entries(page);
						listed.putAll(pageEntries);
						returned.add(this.mirrorsToolParams ? withoutInvalid(page, pageEntries) : page);
					}
					ListToolsResult result = Listings.allTools(returned);
					Map<String, Entry> kept = this.mirrorsToolParams ? Collections.unmodifiableMap(listed)
							: Collections.<String, Entry>emptyMap();
					State previous = this.state.getAndUpdate(current -> current.generation() == generation
							? new State(generation + 1, kept, Listing.of(result)) : current);
					if (this.mirrorsToolParams) {
						listed.forEach((name, entry) -> warnIfNewlyInvalid(previous.entries().get(name), entry));
					}
					return new Listed(listed, result);
				});
		});
	}

	private static Map<String, Entry> entries(ListToolsResult page) {
		long ttlMs = page.ttlMs() == null ? 0 : page.ttlMs();
		Map<String, Entry> entries = new LinkedHashMap<>();
		for (Tool tool : page.tools()) {
			entries.put(tool.name(), Entry.of(tool, ttlMs));
		}
		return entries;
	}

	private static ListToolsResult withoutInvalid(ListToolsResult page, Map<String, Entry> entries) {
		List<Tool> valid = Collections.unmodifiableList(page.tools()
			.stream()
			.filter(tool -> entries.get(tool.name()).problem() == null)
			.collect(Collectors.toList()));
		if (valid.size() == page.tools().size()) {
			return page;
		}
		return new ListToolsResult(valid, page.nextCursor(), page.ttlMs(), page.cacheScope(), page.resultType(),
				page.meta());
	}

	// Each listing repeats the definitions, so a tool is reported once per change of its
	// definition rather than on every refresh.
	private static void warnIfNewlyInvalid(@Nullable Entry previous, Entry entry) {
		if (entry.problem() == null) {
			return;
		}
		if (previous != null && previous.tool().equals(entry.tool())) {
			return;
		}
		logger.warn("Leaving out tool '{}': {}", entry.tool().name(), entry.problem());
	}

	@Nullable private static Object resolve(@Nullable Object arguments, List<String> path) {
		Object value = arguments;
		for (String key : path) {
			if (!(value instanceof Map<?, ?>)) {
				return null;
			}
			Map<?, ?> object = (Map<?, ?>) value;
			value = object.get(key);
		}
		return value;
	}

	private static String headerValue(Type type, Object value) {
		if (type == Type.INTEGER && value instanceof Number) {
			BigDecimal decimal = decimal((Number) value);
			if (decimal != null) {
				// A whole number in any form, such as 42.0, is sent as 42.
				return decimal.stripTrailingZeros().toPlainString();
			}
		}
		return String.valueOf(value);
	}

	@Nullable private static BigDecimal decimal(Number number) {
		if (number instanceof BigDecimal) {
			return (BigDecimal) number;
		}
		if (number instanceof BigInteger) {
			return new BigDecimal((BigInteger) number);
		}
		if (number instanceof Double || number instanceof Float) {
			double value = number.doubleValue();
			return Double.isFinite(value) ? BigDecimal.valueOf(value) : null;
		}
		return BigDecimal.valueOf(number.longValue());
	}

	private static final class State {

		private final long generation;

		private final Map<String, Entry> entries;

		@Nullable private final Listing listing;

		private State(long generation, Map<String, Entry> entries, @Nullable Listing listing) {
			this.generation = generation;
			this.entries = entries;
			this.listing = listing;
		}

		long generation() {
			return this.generation;
		}

		Map<String, Entry> entries() {
			return this.entries;
		}

		@Nullable Listing listing() {
			return this.listing;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof State)) {
				return false;
			}
			State that = (State) o;
			return this.generation == that.generation && Objects.equals(this.entries, that.entries)
					&& Objects.equals(this.listing, that.listing);
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.generation, this.entries, this.listing);
		}

		@Override
		public String toString() {
			return "State[generation=" + this.generation + ", entries=" + this.entries + ", listing=" + this.listing
					+ "]";
		}

	}

	private static final class Listed {

		private final Map<String, Entry> entries;

		private final ListToolsResult result;

		private Listed(Map<String, Entry> entries, ListToolsResult result) {
			this.entries = entries;
			this.result = result;
		}

		Map<String, Entry> entries() {
			return this.entries;
		}

		ListToolsResult result() {
			return this.result;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof Listed)) {
				return false;
			}
			Listed that = (Listed) o;
			return Objects.equals(this.entries, that.entries) && Objects.equals(this.result, that.result);
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.entries, this.result);
		}

		@Override
		public String toString() {
			return "Listed[entries=" + this.entries + ", result=" + this.result + "]";
		}

	}

	/**
	 * A listing of all tools, kept until its {@code ttlMs} has passed.
	 */
	private static final class Listing {

		private final ListToolsResult result;

		private final long expiresAtNanos;

		private Listing(ListToolsResult result, long expiresAtNanos) {
			this.result = result;
			this.expiresAtNanos = expiresAtNanos;
		}

		ListToolsResult result() {
			return this.result;
		}

		long expiresAtNanos() {
			return this.expiresAtNanos;
		}

		// A listing with no ttlMs may not be kept at all.
		@Nullable static Listing of(ListToolsResult result) {
			long ttlMs = result.ttlMs() == null ? 0 : result.ttlMs();
			return ttlMs > 0 ? new Listing(result, Deadlines.after(Duration.ofMillis(ttlMs))) : null;
		}

		boolean isFresh() {
			return System.nanoTime() - this.expiresAtNanos < 0;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof Listing)) {
				return false;
			}
			Listing that = (Listing) o;
			return Objects.equals(this.result, that.result) && this.expiresAtNanos == that.expiresAtNanos;
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.result, this.expiresAtNanos);
		}

		@Override
		public String toString() {
			return "Listing[result=" + this.result + ", expiresAtNanos=" + this.expiresAtNanos + "]";
		}

	}

	/**
	 * A listed tool, with its valid annotations or, if any is invalid, the problem.
	 */
	private static final class Entry {

		private final Tool tool;

		private final List<Annotation> valid;

		@Nullable private final String problem;

		private final long expiresAtNanos;

		private Entry(Tool tool, List<Annotation> valid, @Nullable String problem, long expiresAtNanos) {
			this.tool = tool;
			this.valid = valid;
			this.problem = problem;
			this.expiresAtNanos = expiresAtNanos;
		}

		Tool tool() {
			return this.tool;
		}

		List<Annotation> valid() {
			return this.valid;
		}

		@Nullable String problem() {
			return this.problem;
		}

		long expiresAtNanos() {
			return this.expiresAtNanos;
		}

		static Entry of(Tool tool, long ttlMs) {
			ToolParamHeaderAnnotations parsed = ToolParamHeaderAnnotations.parse(tool);
			String problem = parsed.isValid() ? null
					: "invalid " + ToolParamHeaderAnnotations.KEYWORD + " annotations: "
							+ parsed.invalid()
								.stream()
								.map(ToolParamHeaderAnnotations.InvalidAnnotation::describe)
								.collect(Collectors.joining("; "));
			return new Entry(tool, parsed.valid(), problem, Deadlines.after(Duration.ofMillis(Math.max(ttlMs, 0))));
		}

		List<Annotation> annotations() {
			if (this.problem != null) {
				throw new IllegalArgumentException(
						"Tool '" + this.tool.name() + "' can't be called over this transport: " + this.problem);
			}
			return this.valid;
		}

		boolean isFresh() {
			return System.nanoTime() - this.expiresAtNanos < 0;
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof Entry)) {
				return false;
			}
			Entry that = (Entry) o;
			return Objects.equals(this.tool, that.tool) && Objects.equals(this.valid, that.valid)
					&& Objects.equals(this.problem, that.problem) && this.expiresAtNanos == that.expiresAtNanos;
		}

		@Override
		public int hashCode() {
			return Objects.hash(this.tool, this.valid, this.problem, this.expiresAtNanos);
		}

		@Override
		public String toString() {
			return "Entry[tool=" + this.tool + ", valid=" + this.valid + ", problem=" + this.problem
					+ ", expiresAtNanos=" + this.expiresAtNanos + "]";
		}

	}

}
