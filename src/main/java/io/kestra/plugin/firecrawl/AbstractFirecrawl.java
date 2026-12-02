package io.kestra.plugin.firecrawl;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import com.firecrawl.client.FirecrawlClient;
import com.firecrawl.models.ScrapeOptions;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;

import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;
import okhttp3.Credentials;
import okhttp3.OkHttpClient;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractFirecrawl extends Task implements FirecrawlInterface {

    // Mirrors the Firecrawl client's own HTTP timeout, which an injected OkHttp client replaces.
    private static final Duration DEFAULT_HTTP_TIMEOUT = Duration.ofMinutes(5);

    @NotNull
    @ToString.Exclude
    protected Property<String> apiKey;

    protected Property<String> baseUrl;

    @Builder.Default
    protected Property<List<String>> formats = Property.ofValue(List.of("markdown"));

    protected Property<Boolean> onlyMainContent;

    protected Property<List<String>> includeTags;

    protected Property<List<String>> excludeTags;

    protected Property<Duration> waitFor;

    protected Property<Duration> requestTimeout;

    // Excluded from toString so the proxy credentials can never be logged.
    @ToString.Exclude
    protected ProxyConfiguration proxy;

    protected FirecrawlClient client(RunContext runContext) throws IllegalVariableEvaluationException {
        var builder = FirecrawlClient.builder()
            .apiKey(runContext.render(this.apiKey).as(String.class).orElseThrow(() -> new IllegalArgumentException("apiKey is required")));

        runContext.render(this.baseUrl).as(String.class).ifPresent(builder::apiUrl);

        var rProxy = proxy(runContext);
        var rRequestTimeout = runContext.render(this.requestTimeout).as(Duration.class);

        // Only replace the SDK's own HTTP client when needed, so the default path is unchanged.
        if (rProxy != null || rRequestTimeout.isPresent()) {
            var requested = rRequestTimeout.orElse(DEFAULT_HTTP_TIMEOUT);
            var httpTimeout = requested.compareTo(DEFAULT_HTTP_TIMEOUT) > 0 ? requested : DEFAULT_HTTP_TIMEOUT;
            builder.httpClient(httpClient(rProxy, httpTimeout));
        }

        return builder.build();
    }

    private record RenderedProxy(Proxy proxy, String username, String password) {
        @Override
        public String toString() {
            return "RenderedProxy[" + proxy + "]";
        }
    }

    private RenderedProxy proxy(RunContext runContext) throws IllegalVariableEvaluationException {
        if (this.proxy == null) {
            return null;
        }

        var rAddress = runContext.render(this.proxy.getAddress()).as(String.class).orElse(null);
        if (rAddress == null || rAddress.isBlank()) {
            throw new IllegalArgumentException("proxy.address is required when proxy is set");
        }

        // ProxyConfiguration defaults `type` to DIRECT, so an omitted type arrives as DIRECT: treat it as HTTP
        // since a proxy address was given.
        var rType = runContext.render(this.proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
        if (rType == Proxy.Type.DIRECT) {
            rType = Proxy.Type.HTTP;
        }

        var rPort = runContext.render(this.proxy.getPort()).as(Integer.class)
            .orElseThrow(() -> new IllegalArgumentException("proxy.port is required when proxy.address is set"));
        var rUsername = runContext.render(this.proxy.getUsername()).as(String.class).orElse(null);
        var rPassword = runContext.render(this.proxy.getPassword()).as(String.class).orElse("");

        // OkHttp's proxyAuthenticator is not used for SOCKS proxies, so credentials would be silently dropped.
        if (rType == Proxy.Type.SOCKS && rUsername != null) {
            throw new IllegalArgumentException("proxy.username and proxy.password are only supported for HTTP proxies");
        }

        return new RenderedProxy(new Proxy(rType, new InetSocketAddress(rAddress, rPort)), rUsername, rPassword);
    }

    private static OkHttpClient httpClient(RenderedProxy rProxy, Duration timeout) {
        var httpClient = new OkHttpClient.Builder()
            .connectTimeout(timeout)
            .readTimeout(timeout)
            .writeTimeout(timeout);

        if (rProxy == null) {
            return httpClient.build();
        }

        httpClient.proxy(rProxy.proxy());
        if (rProxy.username() != null) {
            var credentials = Credentials.basic(rProxy.username(), rProxy.password());
            httpClient.proxyAuthenticator((route, response) -> {
                // Already sent once and rejected: give up instead of looping on 407.
                if (response.request().header("Proxy-Authorization") != null) {
                    return null;
                }
                return response.request().newBuilder().header("Proxy-Authorization", credentials).build();
            });
        }

        return httpClient.build();
    }

    protected ScrapeOptions scrapeOptions(RunContext runContext) throws IllegalVariableEvaluationException {
        var builder = ScrapeOptions.builder();

        var renderedFormats = new ArrayList<Object>(runContext.render(this.formats).asList(String.class));
        if (!renderedFormats.isEmpty()) {
            builder.formats(renderedFormats);
        }

        runContext.render(this.onlyMainContent).as(Boolean.class).ifPresent(builder::onlyMainContent);

        var renderedIncludeTags = runContext.render(this.includeTags).asList(String.class);
        if (!renderedIncludeTags.isEmpty()) {
            builder.includeTags(renderedIncludeTags);
        }

        var renderedExcludeTags = runContext.render(this.excludeTags).asList(String.class);
        if (!renderedExcludeTags.isEmpty()) {
            builder.excludeTags(renderedExcludeTags);
        }

        runContext.render(this.waitFor).as(Duration.class)
            .ifPresent(duration -> builder.waitFor(Math.toIntExact(duration.toMillis())));
        runContext.render(this.requestTimeout).as(Duration.class)
            .ifPresent(duration -> builder.timeout(Math.toIntExact(duration.toMillis())));

        return builder.build();
    }
}
