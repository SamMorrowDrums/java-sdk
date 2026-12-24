/*
 * Copyright 2026-2026 the original author or authors.
 */
package io.modelcontextprotocol.experimental.servercard;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;

/**
 * Experimental SEP-2127 discovery of hosted Server Cards and AI Catalogs. Cards are
 * advisory; live MCP discovery and negotiation remain authoritative.
 */
public final class ServerCardDiscovery {

	private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]");

	private final McpJsonMapper mapper = McpJsonDefaults.getMapper();

	private final HttpClient client;

	private final boolean redirectsDisabled;

	public ServerCardDiscovery() {
		this(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), true);
	}

	/**
	 * Use an injected client. Its responses cannot establish trust unless redirect
	 * handling is explicitly confirmed via the other constructor.
	 * @param client the client for public discovery requests
	 */
	public ServerCardDiscovery(HttpClient client) {
		this(client, false);
	}

	/**
	 * Use an injected client, optionally confirming that it never follows redirects. The
	 * caller is responsible for configuring the client for public requests.
	 * @param client the client for public discovery requests
	 * @param redirectsDisabled whether the caller confirms that redirects are disabled
	 */
	public ServerCardDiscovery(HttpClient client, boolean redirectsDisabled) {
		this.client = Objects.requireNonNull(client);
		this.redirectsDisabled = redirectsDisabled && client.followRedirects() == HttpClient.Redirect.NEVER;
	}

	/**
	 * Fetch a hosted Server Card from an explicit URI, without guessing its path.
	 * @param uri the full card URI
	 * @param etag a previous ETag, or {@code null}
	 * @return the card or a not-modified result
	 * @throws IOException if the request fails or the card is invalid
	 * @throws InterruptedException if the request is interrupted
	 */
	public FetchResult<DiscoveredCard> fetchCard(URI uri, @Nullable String etag)
			throws IOException, InterruptedException {
		var response = fetch(uri, ServerCard.MEDIA_TYPE, etag);
		String validator = etag(response, etag);
		if (response.statusCode() == 304) {
			return new FetchResult<>(Optional.empty(), Optional.ofNullable(validator));
		}
		boolean trusted = this.redirectsDisabled && isHttps(uri) && uri.equals(response.uri())
				&& response.previousResponse().isEmpty();
		var card = new DiscoveredCard(parseCard(readObject(response)), trusted ? uri : null);
		return new FetchResult<>(Optional.of(card), Optional.ofNullable(validator));
	}

	/**
	 * Fetch an AI Catalog from an explicit URI, for example
	 * {@code origin.resolve(ServerCardServlet.CATALOG_PATH)}.
	 * @param uri the full catalog URI
	 * @param etag a previous ETag, or {@code null}
	 * @return the catalog or a not-modified result
	 * @throws IOException if the request fails or the catalog envelope is invalid
	 * @throws InterruptedException if the request is interrupted
	 */
	public FetchResult<AiCatalog> fetchCatalog(URI uri, @Nullable String etag)
			throws IOException, InterruptedException {
		var response = fetch(uri, ServerCardServlet.CATALOG_MEDIA_TYPE, etag);
		String validator = etag(response, etag);
		if (response.statusCode() == 304) {
			return new FetchResult<>(Optional.empty(), Optional.ofNullable(validator));
		}
		var document = readObject(response);
		if (!(document.get("specVersion") instanceof String version) || version.isBlank()
				|| !(document.get("entries") instanceof List<?> entries)) {
			throw new IOException("Invalid AI Catalog: expected specVersion and entries");
		}
		var objects = new ArrayList<CatalogEntry>();
		for (Object item : entries) {
			if (!(item instanceof Map<?, ?> entry) || !(entry.get("identifier") instanceof String id) || id.isBlank()
					|| !(entry.get("type") instanceof String type) || type.isBlank()) {
				throw new IOException("Invalid AI Catalog: each entry requires an identifier and type");
			}
			objects.add(new CatalogEntry(id, type, ServerCard.freezeObject(entry)));
		}
		return new FetchResult<>(Optional.of(new AiCatalog(response.uri(), version, List.copyOf(objects))),
				Optional.ofNullable(validator));
	}

	/**
	 * Discover Server Card entries in catalog order. A card-level failure does not
	 * prevent discovery of other entries; inline cards never establish trust.
	 * @param catalog a fetched catalog
	 * @return the card or failure for each Server Card entry
	 * @throws InterruptedException if a request is interrupted
	 */
	public List<CatalogEntryResult> discoverServerCards(AiCatalog catalog) throws InterruptedException {
		var results = new ArrayList<CatalogEntryResult>();
		for (var entry : catalog.entries()) {
			if (ServerCard.MEDIA_TYPE.equals(entry.type())) {
				try {
					results.add(new CatalogEntryResult(entry.identifier(),
							Optional.of(discoverEntry(catalog.uri(), entry.fields())), Optional.empty()));
				}
				catch (IOException | IllegalArgumentException ex) {
					results.add(new CatalogEntryResult(entry.identifier(), Optional.empty(), Optional.of(ex)));
				}
			}
		}
		return List.copyOf(results);
	}

	private DiscoveredCard discoverEntry(URI catalogUri, Map<String, Object> entry)
			throws IOException, InterruptedException {
		if (entry.get("url") instanceof String url && !url.isBlank() && !entry.containsKey("data")) {
			return fetchCard(catalogUri.resolve(url), null).document().orElseThrow();
		}
		if (entry.get("data") instanceof Map<?, ?> data && !entry.containsKey("url")) {
			return new DiscoveredCard(parseCard(ServerCard.freezeObject(data)), null);
		}
		throw new IOException("Invalid AI Catalog Server Card entry: expected either a URL or an inline card");
	}

	private HttpResponse<byte[]> fetch(URI uri, String accept, @Nullable String etag)
			throws IOException, InterruptedException {
		String host = uri.getHost();
		if (host == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null || !(isHttps(uri)
				|| ("http".equalsIgnoreCase(uri.getScheme()) && LOOPBACK.contains(host.toLowerCase(Locale.ROOT))))) {
			throw new IllegalArgumentException("Discovery requires an HTTPS URI, or HTTP on loopback");
		}
		var request = HttpRequest.newBuilder(uri).header("Accept", accept).GET();
		if (etag != null) {
			request.header("If-None-Match", etag);
		}
		var response = this.client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
		int status = response.statusCode();
		if ((status != 304 || etag == null) && (status < 200 || status >= 300)) {
			throw new IOException("Discovery request failed with HTTP " + status);
		}
		return response;
	}

	@Nullable private static String etag(HttpResponse<?> response, @Nullable String previous) {
		return response.headers().firstValue("ETag").orElse(response.statusCode() == 304 ? previous : null);
	}

	private Map<String, Object> readObject(HttpResponse<byte[]> response) throws IOException {
		var object = this.mapper.readValue(response.body(), ServerCard.JSON_OBJECT);
		if (object == null) {
			throw new IOException("Expected a JSON object in the discovery response");
		}
		return object;
	}

	private ServerCard parseCard(Map<String, Object> document) throws IOException {
		try {
			return ServerCard.of(document, this.mapper);
		}
		catch (IllegalArgumentException ex) {
			throw new IOException("Invalid Server Card", ex);
		}
	}

	private static boolean isHttps(URI uri) {
		return "https".equalsIgnoreCase(uri.getScheme());
	}

	private static int httpsPort(URI uri) {
		return (uri.getPort() == -1) ? 443 : uri.getPort();
	}

	/**
	 * A fetched document and its optional ETag. An empty document means HTTP 304; the
	 * caller should retain the cached document.
	 */
	public record FetchResult<T>(Optional<T> document, Optional<String> etag) {
	}

	/**
	 * A validated catalog envelope and the URI used to resolve hosted entries.
	 */
	public record AiCatalog(URI uri, String specVersion, List<CatalogEntry> entries) {
	}

	/**
	 * The catalog entry's identity, media type and immutable wire-format fields.
	 */
	public record CatalogEntry(String identifier, String type, Map<String, Object> fields) {
	}

	/**
	 * Exactly one of {@code card} and {@code error} is present for a discovered entry.
	 */
	public record CatalogEntryResult(String identifier, Optional<DiscoveredCard> card, Optional<Exception> error) {
	}

	/**
	 * A validated card with its retrieval provenance.
	 */
	public static final class DiscoveredCard {

		private final ServerCard card;

		private final @Nullable URI trustedOrigin;

		private DiscoveredCard(ServerCard card, @Nullable URI trustedOrigin) {
			this.card = card;
			this.trustedOrigin = trustedOrigin;
		}

		public ServerCard card() {
			return this.card;
		}

		/**
		 * Return the extension information only for the same HTTPS origin as the hosted
		 * card, fetched without redirects.
		 * @param remoteIndex index of the remote in the card
		 * @param remoteUri that remote's URI after variable substitution
		 * @return trusted extension information, if present
		 */
		public Optional<Map<?, ?>> trustedExtensionsInfo(int remoteIndex, URI remoteUri) {
			if (this.trustedOrigin == null || !isHttps(remoteUri)
					|| !this.trustedOrigin.getHost().equalsIgnoreCase(remoteUri.getHost())
					|| httpsPort(this.trustedOrigin) != httpsPort(remoteUri)) {
				return Optional.empty();
			}
			if (this.card.document().get("remotes") instanceof List<?> remotes && remoteIndex >= 0
					&& remoteIndex < remotes.size() && remotes.get(remoteIndex) instanceof Map<?, ?> remote
					&& remote.get("extensionsInfo") instanceof Map<?, ?> extensionsInfo) {
				return Optional.of(extensionsInfo);
			}
			return Optional.empty();
		}

	}

}
