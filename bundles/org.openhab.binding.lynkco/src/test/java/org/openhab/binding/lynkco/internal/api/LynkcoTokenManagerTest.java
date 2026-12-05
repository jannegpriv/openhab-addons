/*
 * Copyright (c) 2010-2025 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.lynkco.internal.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.TimeoutException;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.api.ContentResponse;
import org.eclipse.jetty.client.api.Request;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.binding.builder.BridgeBuilder;

/**
 * Regression tests using synthetic tokens and no external network.
 *
 * @author OpenAI - Initial contribution
 */
@NonNullByDefault({})
class LynkcoTokenManagerTest {
    private Bridge bridge;
    private HttpClient client;
    private Request request;
    private ContentResponse response;
    private LynkcoTokenManager tokens;

    static String jwt(long expiry) {
        return "e30." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"exp\":" + expiry + "}").getBytes(StandardCharsets.UTF_8)) + ".test";
    }

    @BeforeEach
    void setup() throws Exception {
        bridge = BridgeBuilder.create(new ThingTypeUID("lynkco:api"), "test").build();
        bridge.setProperty("accessToken", jwt(1));
        bridge.setProperty("refreshToken", "synthetic-refresh");
        client = mock(HttpClient.class);
        request = mock(Request.class, RETURNS_SELF);
        response = mock(ContentResponse.class);
        when(client.newRequest(anyString())).thenReturn(request);
        when(request.send()).thenReturn(response);
        tokens = new LynkcoTokenManager(bridge, client);
    }

    @Test
    void missingOrBlankRefreshTokenRequiresLogin() {
        for (String value : new String[] { null, "", "  " }) {
            bridge.setProperty("refreshToken", value);
            tokens = new LynkcoTokenManager(bridge, client);
            assertTrue(assertThrows(LynkcoApiException.class, tokens::getAccessToken).isAuthenticationError());
        }
        verifyNoInteractions(client);
    }

    @Test
    void rejectedRefreshPreservesAuthenticationError() {
        when(response.getStatus()).thenReturn(400);
        when(response.getContentAsString()).thenReturn("{\"error\":\"invalid_grant\"}");
        assertEquals(LynkcoApiException.ErrorType.REFRESH_TOKEN_EXPIRED,
                assertThrows(LynkcoApiException.class, tokens::getAccessToken).getErrorType());
    }

    @Test
    void httpUnauthorizedRequiresLogin() {
        for (int status : new int[] { 401, 403 }) {
            when(response.getStatus()).thenReturn(status);
            assertTrue(assertThrows(LynkcoApiException.class, tokens::getAccessToken).isAuthenticationError());
        }
    }

    @Test
    void repeatedOutagesDoNotDeleteRefreshTokenOrBecomeLoginErrors() throws Exception {
        when(request.send()).thenThrow(new TimeoutException("synthetic outage"));
        for (int i = 0; i < 9; i++) {
            assertFalse(assertThrows(LynkcoApiException.class, tokens::getAccessToken).isAuthenticationError());
        }
        assertEquals("synthetic-refresh", bridge.getProperties().get("refreshToken"));
    }

    @Test
    void rateLimitsAndServerErrorsRemainRetryable() {
        for (int status : new int[] { 429, 500, 503 }) {
            when(response.getStatus()).thenReturn(status);
            assertFalse(assertThrows(LynkcoApiException.class, tokens::getAccessToken).isAuthenticationError());
        }
        assertEquals("synthetic-refresh", bridge.getProperties().get("refreshToken"));
    }

    @Test
    void successfulRefreshIsCachedAndRetainsNonRotatedRefreshToken() throws Exception {
        String fresh = jwt(Instant.now().plusSeconds(3600).getEpochSecond());
        when(response.getStatus()).thenReturn(200);
        when(response.getContentAsString()).thenReturn("{\"access_token\":\"" + fresh + "\"}");
        assertEquals(fresh, tokens.getAccessToken());
        assertEquals(fresh, tokens.getAccessToken());
        assertEquals("synthetic-refresh", bridge.getProperties().get("refreshToken"));
        verify(request, times(1)).send();
    }

    @Test
    void malformedSuccessDoesNotHideAuthenticationFailure() {
        when(response.getStatus()).thenReturn(200);
        when(response.getContentAsString()).thenReturn("{}");
        assertTrue(assertThrows(LynkcoApiException.class, tokens::getAccessToken).isAuthenticationError());
    }
}
