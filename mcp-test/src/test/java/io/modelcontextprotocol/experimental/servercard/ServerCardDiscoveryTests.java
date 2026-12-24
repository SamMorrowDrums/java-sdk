/*
 * Copyright 2026-2026 the original author or authors.
 */
package io.modelcontextprotocol.experimental.servercard;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.modelcontextprotocol.json.McpJsonDefaults;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIOException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ServerCardDiscoveryTests {

	private static final URI CARD = URI.create("https://example.com/mcp/server-card");

	private static final URI REMOTE = URI.create("https://EXAMPLE.com:443/mcp");

	private static final URI CATALOG = URI.create("https://example.com/.well-known/ai-catalog.json");

	private static final Map<String, Object> EXTENSIONS = Map.of("io.example/feature", Map.of("enabled", true));

	private final HttpClient http = mock(HttpClient.class);

	@Test
	void sendsConditionalCardRequestAndKeepsPreviousValidatorOnNotModified() throws Exception {
		when(this.http.send(any(), any())).thenAnswer(call -> {
			HttpRequest request = call.getArgument(0);
			assertThat(request.uri()).isEqualTo(CARD);
			assertThat(request.headers().firstValue("Accept")).contains(ServerCard.MEDIA_TYPE);
			if (request.headers().firstValue("If-None-Match").isEmpty()) {
				return response(CARD, 200, card(), Map.of("ETag", List.of("\"v1\"")));
			}
			assertThat(request.headers().firstValue("If-None-Match")).contains("\"v1\"");
			return response(CARD, 304, null, Map.of());
		});
		var discovery = new ServerCardDiscovery(this.http);
		var first = discovery.fetchCard(CARD, null);
		assertThat(first.document()).isPresent();
		assertThat(first.etag()).contains("\"v1\"");
		var second = discovery.fetchCard(CARD, first.etag().orElseThrow());
		assertThat(second.document()).isEmpty();
		assertThat(second.etag()).contains("\"v1\"");
	}

	@Test
	void requiresConfirmedNoRedirectAndTheResolvedRemoteOrigin() throws Exception {
		when(this.http.followRedirects()).thenReturn(HttpClient.Redirect.NEVER);
		doReturn(response(CARD, 200, card(), Map.of())).when(this.http).send(any(), any());
		assertThat(new ServerCardDiscovery(this.http).fetchCard(CARD, null)
			.document()
			.orElseThrow()
			.trustedExtensionsInfo(0, REMOTE)).isEmpty();

		var discovery = new ServerCardDiscovery(this.http, true);
		var hosted = discovery.fetchCard(CARD, null).document().orElseThrow();
		assertThat(hosted.trustedExtensionsInfo(0, REMOTE))
			.hasValueSatisfying(info -> assertThat(info).isEqualTo(EXTENSIONS));
		assertThat(hosted.trustedExtensionsInfo(0, URI.create("https://other.example/mcp"))).isEmpty();
		assertThat(hosted.trustedExtensionsInfo(0, URI.create("https://example.com:8443/mcp"))).isEmpty();
		assertThat(hosted.trustedExtensionsInfo(0, URI.create("http://example.com/mcp"))).isEmpty();
		assertThat(hosted.trustedExtensionsInfo(1, REMOTE)).isEmpty();

		var redirected = response(CARD, 200, card(), Map.of());
		doReturn(Optional.of(response(CARD, 302, null, Map.of()))).when(redirected).previousResponse();
		when(this.http.<byte[]>send(any(), any())).thenReturn(redirected);
		assertThat(discovery.fetchCard(CARD, null).document().orElseThrow().trustedExtensionsInfo(0, REMOTE)).isEmpty();

		URI local = URI.create("http://localhost:8080/mcp/server-card");
		doReturn(response(local, 200, card(), Map.of())).when(this.http).send(any(), any());
		assertThat(discovery.fetchCard(local, null)
			.document()
			.orElseThrow()
			.trustedExtensionsInfo(0, local.resolve("/mcp"))).isEmpty();
	}

	@Test
	void rejectsRedirectResponsesAndInvalidDocuments() throws Exception {
		var discovery = new ServerCardDiscovery(this.http);
		doReturn(response(CARD, 302, null, Map.of())).when(this.http).send(any(), any());
		assertThatIOException().isThrownBy(() -> discovery.fetchCard(CARD, null)).withMessageContaining("302");
		doReturn(response(CARD, 304, null, Map.of())).when(this.http).send(any(), any());
		assertThatIOException().isThrownBy(() -> discovery.fetchCard(CARD, null)).withMessageContaining("304");
		doReturn(response(CARD, 200, Map.of("name", "incomplete"), Map.of())).when(this.http).send(any(), any());
		assertThatIOException().isThrownBy(() -> discovery.fetchCard(CARD, null)).withMessage("Invalid Server Card");
		doReturn(response(CATALOG, 200, Map.of("entries", List.of()), Map.of())).when(this.http).send(any(), any());
		assertThatIOException().isThrownBy(() -> discovery.fetchCatalog(CATALOG, null))
			.withMessageContaining("Invalid AI Catalog");
		assertThatIllegalArgumentException()
			.isThrownBy(() -> discovery.fetchCard(URI.create("http://example.com/mcp/server-card"), null));
	}

	@Test
	void discoversOnlyCardEntriesAndKeepsInlineCardsAdvisoryAndFailuresLocal() throws Exception {
		var catalog = Map.of("specVersion", "1.0", "entries",
				List.of(Map.of("identifier", "ignored", "type", "application/other", "url", "/ignored"),
						Map.of("identifier", "failed", "type", ServerCard.MEDIA_TYPE, "url", "/missing"),
						Map.of("identifier", "inline", "type", ServerCard.MEDIA_TYPE, "data", card()),
						Map.of("identifier", "hosted", "type", ServerCard.MEDIA_TYPE, "url", "../mcp/server-card")));
		when(this.http.followRedirects()).thenReturn(HttpClient.Redirect.NEVER);
		when(this.http.send(any(), any())).thenAnswer(call -> {
			HttpRequest request = call.getArgument(0);
			if (request.uri().equals(CATALOG)) {
				assertThat(request.headers().firstValue("Accept")).contains(ServerCardServlet.CATALOG_MEDIA_TYPE);
				return response(CATALOG, 200, catalog, Map.of());
			}
			assertThat(request.headers().firstValue("Accept")).contains(ServerCard.MEDIA_TYPE);
			if (request.uri().equals(CARD)) {
				return response(CARD, 200, card(), Map.of());
			}
			assertThat(request.uri()).isEqualTo(CATALOG.resolve("/missing"));
			return response(request.uri(), 404, null, Map.of());
		});
		var discovery = new ServerCardDiscovery(this.http, true);
		var entries = discovery.discoverServerCards(discovery.fetchCatalog(CATALOG, null).document().orElseThrow());
		assertThat(entries).extracting(ServerCardDiscovery.CatalogEntryResult::identifier)
			.containsExactly("failed", "inline", "hosted");
		assertThat(entries.get(0).card()).isEmpty();
		assertThat(entries.get(0).error()).hasValueSatisfying(error -> assertThat(error).hasMessageContaining("404"));
		assertThat(entries.get(1).card().orElseThrow().trustedExtensionsInfo(0, REMOTE)).isEmpty();
		assertThat(entries.get(2).card().orElseThrow().trustedExtensionsInfo(0, REMOTE)).isPresent();
	}

	private static Map<String, Object> card() {
		return Map.of("$schema", ServerCard.SCHEMA, "name", "com.example/test", "version", "1.0.0", "description",
				"Test server", "remotes", List.of(Map.of("type", "streamable-http", "url", "https://{host}/mcp",
						"variables", Map.of("host", Map.of("default", "example.com")), "extensionsInfo", EXTENSIONS)));
	}

	@SuppressWarnings("unchecked")
	private static HttpResponse<byte[]> response(URI uri, int status, Object document,
			Map<String, List<String>> headers) throws IOException {
		HttpResponse<byte[]> response = mock(HttpResponse.class);
		when(response.uri()).thenReturn(uri);
		when(response.statusCode()).thenReturn(status);
		when(response.headers()).thenReturn(HttpHeaders.of(headers, (name, value) -> true));
		when(response.body()).thenReturn(McpJsonDefaults.getMapper().writeValueAsBytes(document));
		return response;
	}

}
