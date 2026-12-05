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

import java.net.CookieManager;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.api.ContentResponse;
import org.eclipse.jetty.client.api.Request;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

/**
 * Verifies authentication failures survive both real platform HTTP adapters.
 *
 * @author OpenAI - Initial contribution
 */
@NonNullByDefault({})
class PlatformAuthenticationTest {
    private HttpClient client;
    private LynkcoTokenManager tokens;
    private ContentResponse response;

    @BeforeEach
    void setup() throws Exception {
        client = mock(HttpClient.class);
        tokens = mock(LynkcoTokenManager.class);
        when(tokens.getAccessToken()).thenReturn("synthetic-access");
        when(tokens.getCccToken()).thenReturn("synthetic-ccc");
        when(tokens.getSnowflakeId()).thenReturn("synthetic-id");
        when(tokens.getDeviceUuid()).thenReturn("synthetic-device");
        when(tokens.getUserId(anyString(), anyString())).thenReturn("synthetic-user");
        when(client.getCookieStore()).thenReturn(new CookieManager().getCookieStore());
        Request request = mock(Request.class, RETURNS_SELF);
        response = mock(ContentResponse.class);
        when(client.newRequest(anyString())).thenReturn(request);
        when(request.send()).thenReturn(response);
        when(response.getContentAsString()).thenReturn("{}");
    }

    @Test
    void gatewayDataUnauthorizedIsNotSwallowedAsMissingData() {
        when(response.getStatus()).thenReturn(200, 401);
        GatewayPlatform platform = new GatewayPlatform(new Gson(), client, tokens);
        assertTrue(assertThrows(LynkcoApiException.class, () -> platform.fetchVehicleData("SYNTHETIC"))
                .isAuthenticationError());
    }

    @Test
    void gatewaySessionUnauthorizedSurvivesPropagation() {
        when(response.getStatus()).thenReturn(401);
        GatewayPlatform platform = new GatewayPlatform(new Gson(), client, tokens);
        assertTrue(assertThrows(LynkcoApiException.class, () -> platform.fetchVehicleData("SYNTHETIC"))
                .isAuthenticationError());
    }

    @Test
    void cccDataUnauthorizedIsNotWrappedAsNetworkError() {
        when(response.getStatus()).thenReturn(401);
        CccPlatform platform = new CccPlatform(new Gson(), client, tokens);
        assertTrue(assertThrows(LynkcoApiException.class, () -> platform.fetchVehicleData("SYNTHETIC"))
                .isAuthenticationError());
    }

    @Test
    void cccCommandUnauthorizedDoesNotSilentlyReturnFalse() {
        when(response.getStatus()).thenReturn(401);
        CccPlatform platform = new CccPlatform(new Gson(), client, tokens);
        assertTrue(assertThrows(LynkcoApiException.class, () -> platform.stopClimate("SYNTHETIC"))
                .isAuthenticationError());
    }
}
