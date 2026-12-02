package io.kestra.plugin.firecrawl;

import java.net.Proxy;
import java.util.Base64;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.core.utils.IdUtils;

import jakarta.inject.Inject;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class ScrapeProxyTest {

    // The target host is unresolvable on purpose: it can only be reached through the proxy.
    private static final String TARGET = "http://firecrawl.invalid:8080";
    private static final String SCRAPE_PATH = "/v2/scrape";

    @RegisterExtension
    static WireMockExtension proxyServer = WireMockExtension.newInstance()
        .options(wireMockConfig().dynamicPort())
        .build();

    @Inject
    private RunContextFactory runContextFactory;

    private static void stubProxy(String username, String password) {
        var expected = "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes());

        proxyServer.stubFor(post(urlEqualTo(SCRAPE_PATH))
            .atPriority(10)
            .willReturn(aResponse().withStatus(407).withHeader("Proxy-Authenticate", "Basic realm=\"proxy\"")));
        proxyServer.stubFor(post(urlEqualTo(SCRAPE_PATH))
            .atPriority(1)
            .withHeader("Proxy-Authorization", equalTo(expected))
            .willReturn(okJson("""
                {"success": true, "data": {"markdown": "# Through proxy", "metadata": {"statusCode": 200}}}
                """)));
    }

    private Scrape.ScrapeBuilder<?, ?> scrape() {
        return Scrape.builder()
            .id(IdUtils.create())
            .type(Scrape.class.getName())
            .apiKey(Property.ofValue("fc-test"))
            .baseUrl(Property.ofValue(TARGET))
            .url(Property.ofValue("https://example.com"))
            .proxy(ProxyConfiguration.builder()
                .type(Property.ofValue(Proxy.Type.HTTP))
                .address(Property.ofValue("localhost"))
                .port(Property.ofValue(proxyServer.getPort()))
                .username(Property.ofExpression("{{ proxyUser }}"))
                .password(Property.ofExpression("{{ proxyPassword }}"))
                .build());
    }

    @Test
    void shouldScrapeThroughAuthenticatedProxy() throws Exception {
        proxyServer.resetAll();
        stubProxy("user", "s3cret");

        var runContext = runContextFactory.of(Map.of("proxyUser", "user", "proxyPassword", "s3cret"));
        var output = scrape().build().run(runContext);

        assertThat(output.getMarkdown(), is("# Through proxy"));
        proxyServer.verify(1, postRequestedFor(urlEqualTo(SCRAPE_PATH))
            .withHeader("Proxy-Authorization", equalTo("Basic " + Base64.getEncoder().encodeToString("user:s3cret".getBytes()))));
    }

    @Test
    void shouldFailWithWrongProxyCredentialsWithoutLooping() {
        proxyServer.resetAll();
        stubProxy("user", "s3cret");

        var runContext = runContextFactory.of(Map.of("proxyUser", "user", "proxyPassword", "wrong"));
        var task = scrape().build();

        var exception = assertThrows(Exception.class, () -> task.run(runContext));
        assertThat(exception.getMessage(), containsString("407"));
        // One challenge-less attempt plus a single authenticated retry, then the authenticator gives up.
        proxyServer.verify(2, postRequestedFor(urlEqualTo(SCRAPE_PATH)));
    }

    @Test
    void shouldFailWithoutProxyCredentials() {
        proxyServer.resetAll();
        stubProxy("user", "s3cret");

        var runContext = runContextFactory.of(Map.of());
        var task = scrape()
            .proxy(ProxyConfiguration.builder()
                .type(Property.ofValue(Proxy.Type.HTTP))
                .address(Property.ofValue("localhost"))
                .port(Property.ofValue(proxyServer.getPort()))
                .build())
            .build();

        var exception = assertThrows(Exception.class, () -> task.run(runContext));
        assertThat(exception.getMessage(), containsString("407"));
        proxyServer.verify(1, postRequestedFor(urlEqualTo(SCRAPE_PATH)));
    }

    @Test
    void shouldRejectSocksProxyWithCredentials() {
        proxyServer.resetAll();
        stubProxy("user", "s3cret");

        var runContext = runContextFactory.of(Map.of("proxyUser", "user", "proxyPassword", "s3cret"));
        var task = scrape()
            .proxy(ProxyConfiguration.builder()
                .type(Property.ofValue(Proxy.Type.SOCKS))
                .address(Property.ofValue("localhost"))
                .port(Property.ofValue(proxyServer.getPort()))
                .username(Property.ofExpression("{{ proxyUser }}"))
                .password(Property.ofExpression("{{ proxyPassword }}"))
                .build())
            .build();

        assertThrows(IllegalArgumentException.class, () -> task.run(runContext));
        proxyServer.verify(0, postRequestedFor(urlEqualTo(SCRAPE_PATH)));
    }

    @Test
    void shouldDefaultProxyTypeToHttpWhenOmittedInYaml() throws Exception {
        proxyServer.resetAll();
        stubProxy("user", "s3cret");

        var yaml = """
            id: %s
            type: io.kestra.plugin.firecrawl.Scrape
            apiKey: fc-test
            baseUrl: %s
            url: https://example.com
            proxy:
              address: localhost
              port: %d
              username: user
              password: s3cret
            """.formatted(IdUtils.create(), TARGET, proxyServer.getPort());
        var task = JacksonMapper.ofYaml().readValue(yaml, Scrape.class);

        var output = task.run(runContextFactory.of(Map.of()));

        assertThat(output.getMarkdown(), is("# Through proxy"));
        proxyServer.verify(1, postRequestedFor(urlEqualTo(SCRAPE_PATH))
            .withHeader("Proxy-Authorization", equalTo("Basic " + Base64.getEncoder().encodeToString("user:s3cret".getBytes()))));
    }

    @Test
    void shouldRejectProxyWithoutAddress() {
        var task = scrape()
            .proxy(ProxyConfiguration.builder()
                .port(Property.ofValue(proxyServer.getPort()))
                .build())
            .build();

        var exception = assertThrows(IllegalArgumentException.class, () -> task.run(runContextFactory.of(Map.of())));
        assertThat(exception.getMessage(), is("proxy.address is required when proxy is set"));
    }
}
