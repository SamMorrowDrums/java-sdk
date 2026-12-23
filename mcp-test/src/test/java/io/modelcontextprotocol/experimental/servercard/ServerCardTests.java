/*
 * Copyright 2026-2026 the original author or authors.
 */
package io.modelcontextprotocol.experimental.servercard;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.Test;

import io.modelcontextprotocol.json.McpJsonDefaults;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ServerCardTests {

	private static final Map<String, Object> EXTENSIONS = Map.of("io.example/feature", Map.of("enabled", true));

	@Test
	void validatesAndSnapshotsCard() throws IOException {
		var remote = new LinkedHashMap<>(Map.of("type", "streamable-http", "url", "https://example.com/mcp"));
		Map<String, Object> source = new LinkedHashMap<>(card("https://example.com/mcp"));
		source.put("remotes", List.of(remote));
		ServerCard card = ServerCard.of(source);
		remote.put("type", "stdio");
		assertThat(card.document().get("remotes"))
			.isEqualTo(List.of(Map.of("type", "streamable-http", "url", "https://example.com/mcp")));
		assertThatIllegalArgumentException().isThrownBy(() -> ServerCard.of(source));
		source.put("remotes", List.of());
		source.put("packages", List.of());
		assertThatIllegalArgumentException().isThrownBy(() -> ServerCard.of(source));
		source.remove("packages");
		source.put("version", "1.x");
		assertThatIllegalArgumentException().isThrownBy(() -> ServerCard.of(source));
	}

	@Test
	void servletHonorsConditionalRequestsAndExposesTheValidator() throws Exception {
		var servlet = ServerCardServlet.card(ServerCard.of(card("https://example.com/mcp")));
		var request = mock(HttpServletRequest.class);
		when(request.getHeaders("If-None-Match")).thenReturn(Collections.emptyEnumeration());
		var headers = new LinkedHashMap<String, String>();
		var head = mock(HttpServletResponse.class);
		doAnswer(call -> headers.put(call.getArgument(0), call.getArgument(1))).when(head).setHeader(any(), any());
		servlet.doHead(request, head);
		assertThat(headers).containsEntry("Access-Control-Expose-Headers", "ETag").containsKey("ETag");
		verify(head).setContentType(ServerCard.MEDIA_TYPE);

		when(request.getHeaders("If-None-Match"))
			.thenReturn(Collections.enumeration(List.of("\"older\", W/" + headers.get("ETag"))));
		var conditional = mock(HttpServletResponse.class);
		servlet.doGet(request, conditional);
		verify(conditional).setStatus(304);
		verify(conditional).setHeader("ETag", headers.get("ETag"));
	}

	@Test
	void catalogReferencesAnExplicitCardUrl() throws Exception {
		assertThatIllegalArgumentException()
			.isThrownBy(() -> ServerCardServlet.catalog("test", URI.create("/mcp/server-card")));
		var servlet = ServerCardServlet.catalog("test", URI.create("https://example.com/mcp/server-card"));
		var request = mock(HttpServletRequest.class);
		when(request.getHeaders("If-None-Match")).thenReturn(Collections.emptyEnumeration());
		var body = new ByteArrayOutputStream();
		var response = mock(HttpServletResponse.class);
		when(response.getOutputStream()).thenReturn(new ServletOutputStream() {
			@Override
			public void write(int b) {
				body.write(b);
			}

			@Override
			public boolean isReady() {
				return true;
			}

			@Override
			public void setWriteListener(WriteListener listener) {
			}
		});
		servlet.doGet(request, response);
		var catalog = McpJsonDefaults.getMapper().readValue(body.toString(), Map.class);
		assertThat(catalog).containsEntry("specVersion", "1.0")
			.containsEntry("entries", List.of(Map.of("identifier", "test", "type", ServerCard.MEDIA_TYPE, "url",
					"https://example.com/mcp/server-card")));
	}

	private static Map<String, Object> card(String remote) {
		return Map.of("$schema", ServerCard.SCHEMA, "name", "com.example/test", "version", "1.0.0", "description",
				"Test server", "remotes",
				List.of(Map.of("type", "streamable-http", "url", remote, "extensionsInfo", EXTENSIONS)));
	}

}
