package com.platform.order.client;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.util.function.Supplier;

final class Http {
    private Http() {}

    static RestClient client(String baseUrl, int connectMs, int readMs) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(connectMs);
        f.setReadTimeout(readMs);
        return RestClient.builder().baseUrl(baseUrl).requestFactory(f).build();
    }

    /** Network-level failure (timeout, refused, reset) => transient. */
    static <T> T call(Supplier<T> action) {
        try { return action.get(); }
        catch (ResourceAccessException e) { throw new TransientDownstreamException("network: " + e.getMessage(), e); }
    }
}
