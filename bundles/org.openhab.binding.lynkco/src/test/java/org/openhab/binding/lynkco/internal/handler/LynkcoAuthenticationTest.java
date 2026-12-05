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
package org.openhab.binding.lynkco.internal.handler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jetty.client.HttpClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openhab.binding.lynkco.internal.LynkcoVehicleConfiguration;
import org.openhab.binding.lynkco.internal.api.GatewayPlatform;
import org.openhab.binding.lynkco.internal.api.LynkcoApiException;
import org.openhab.binding.lynkco.internal.api.LynkcoTokenManager;
import org.openhab.binding.lynkco.internal.api.VehiclePlatform;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.thing.binding.builder.BridgeBuilder;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.thing.binding.builder.ThingStatusInfoBuilder;

import com.google.gson.Gson;

/**
 * Exercises real polling and bridge handlers with isolated synthetic vehicle responses.
 *
 * @author OpenAI - Initial contribution
 */
@NonNullByDefault({})
class LynkcoAuthenticationTest {
    private Bridge bridge;
    private Thing vehicle;
    private LynkcoBridgeHandler account;
    private LynkcoVehicleHandler handler;
    private VehiclePlatform platform;

    @BeforeEach
    void setup() throws Exception {
        bridge = BridgeBuilder.create(new ThingTypeUID("lynkco:api"), "test").build();
        vehicle = ThingBuilder.create(new ThingTypeUID("lynkco:vehicle"), "test").withBridge(bridge.getUID()).build();
        account = spy(new LynkcoBridgeHandler(bridge, mock(HttpClient.class), new Gson()));
        bridge.setHandler(account);
        ThingHandlerCallback callback = mock(ThingHandlerCallback.class);
        doAnswer(invocation -> {
            Thing thing = invocation.getArgument(0);
            thing.setStatusInfo(invocation.getArgument(1));
            return null;
        }).when(callback).statusUpdated(any(Thing.class), any(ThingStatusInfo.class));
        when(callback.getBridge(bridge.getUID())).thenReturn(bridge);
        account.setCallback(callback);
        handler = new LynkcoVehicleHandler(vehicle);
        handler.setCallback(callback);
        platform = mock(VehiclePlatform.class);
        doReturn(platform).when(account).getVehiclePlatform(any());
        LynkcoVehicleConfiguration config = new LynkcoVehicleConfiguration();
        config.vin = "SYNTHETIC";
        config.refresh = 5;
        config.forceLocationRefresh = false;
        field("config", config);
        field("currentIntervalSeconds", 300L);
        bridge.setStatusInfo(ThingStatusInfoBuilder.create(ThingStatus.ONLINE).build());
    }

    private void field(String name, Object value) throws Exception {
        Field f = LynkcoVehicleHandler.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(handler, value);
    }

    private void poll() throws Exception {
        Method m = LynkcoVehicleHandler.class.getDeclaredMethod("pollVehicleData");
        m.setAccessible(true);
        m.invoke(handler);
    }

    @Test
    void expiredCredentialsTakeAccountOfflineAndSuccessfulReadRestoresIt() throws Exception {
        when(platform.fetchVehicleData(anyString()))
                .thenThrow(new LynkcoApiException("expired", LynkcoApiException.ErrorType.AUTHENTICATION_REQUIRED));
        poll();
        assertEquals(ThingStatus.OFFLINE, bridge.getStatus());
        assertEquals(ThingStatusDetail.CONFIGURATION_ERROR, bridge.getStatusInfo().getStatusDetail());
        assertTrue(bridge.getStatusInfo().getDescription().contains("re-authenticate"));
        assertEquals(ThingStatus.OFFLINE, vehicle.getStatus());
        assertEquals(ThingStatusDetail.BRIDGE_OFFLINE, vehicle.getStatusInfo().getStatusDetail());

        LynkcoDTO data = new LynkcoDTO();
        data.shadow.evs.chargerStatusData.updatedAt = "2026-12-05T14:00:00Z";
        doReturn(data).when(platform).fetchVehicleData(anyString());
        poll();
        assertEquals(ThingStatus.ONLINE, bridge.getStatus());
        assertEquals(ThingStatus.ONLINE, vehicle.getStatus());
    }

    @Test
    void realGatewayAndTokenManagerPropagateMissingRefreshTokenToAccount() throws Exception {
        HttpClient http = mock(HttpClient.class);
        VehiclePlatform gateway = new GatewayPlatform(new Gson(), http, new LynkcoTokenManager(bridge, http));
        doReturn(gateway).when(account).getVehiclePlatform(any());
        poll();
        assertEquals(ThingStatus.OFFLINE, bridge.getStatus());
        assertEquals(ThingStatusDetail.CONFIGURATION_ERROR, bridge.getStatusInfo().getStatusDetail());
        assertEquals(ThingStatusDetail.BRIDGE_OFFLINE, vehicle.getStatusInfo().getStatusDetail());
        verifyNoInteractions(http);
    }

    @Test
    void networkFailureDoesNotClaimThatLoginExpired() throws Exception {
        when(platform.fetchVehicleData(anyString()))
                .thenThrow(new LynkcoApiException("timeout", LynkcoApiException.ErrorType.NETWORK_ERROR));
        poll();
        assertEquals(ThingStatus.ONLINE, bridge.getStatus());
        assertEquals(ThingStatusDetail.COMMUNICATION_ERROR, vehicle.getStatusInfo().getStatusDetail());
    }

    @Test
    void commandAuthenticationFailureAlsoInvalidatesAccount() throws Exception {
        doThrow(new LynkcoApiException("expired", LynkcoApiException.ErrorType.REFRESH_TOKEN_EXPIRED)).when(platform)
                .unlockGlovebox(anyString());
        handler.actionGloveboxUnlock();
        assertEquals(ThingStatus.OFFLINE, bridge.getStatus());
    }

    @Test
    void allAuthenticationFailuresAreRecognized() {
        for (LynkcoApiException.ErrorType type : new LynkcoApiException.ErrorType[] {
                LynkcoApiException.ErrorType.AUTHENTICATION_REQUIRED,
                LynkcoApiException.ErrorType.AUTHENTICATION_FAILED, LynkcoApiException.ErrorType.TOKEN_EXPIRED,
                LynkcoApiException.ErrorType.REFRESH_TOKEN_EXPIRED }) {
            bridge.setStatusInfo(ThingStatusInfoBuilder.create(ThingStatus.ONLINE).build());
            account.handleApiFailure(new LynkcoApiException("test", type));
            assertEquals(ThingStatus.OFFLINE, bridge.getStatus());
        }
    }

    @Test
    void pendingLoginIsNotOverwrittenByAnUnrelatedSuccess() {
        bridge.setStatusInfo(ThingStatusInfoBuilder.create(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_PENDING)
                .withDescription("Login required").build());
        account.authenticatedRequestSucceeded();
        assertEquals(ThingStatus.OFFLINE, bridge.getStatus());
    }

    @Test
    void newCredentialsRequireSuccessfulApiReadBeforeOnline() {
        bridge.setStatusInfo(ThingStatusInfoBuilder.create(ThingStatus.UNKNOWN).build());
        assertEquals(ThingStatus.UNKNOWN, bridge.getStatus());
        account.authenticatedRequestSucceeded();
        assertEquals(ThingStatus.ONLINE, bridge.getStatus());
    }

    @Test
    void startupNetworkFailureDoesNotRequestManualLoginAndReadRecovers() throws Exception {
        LynkcoTokenManager manager = mock(LynkcoTokenManager.class);
        when(manager.hasValidRefreshToken()).thenReturn(true);
        doThrow(new LynkcoApiException("timeout", LynkcoApiException.ErrorType.NETWORK_ERROR)).when(manager)
                .refreshTokens();
        Field f = LynkcoBridgeHandler.class.getDeclaredField("tokenManager");
        f.setAccessible(true);
        f.set(account, manager);
        Method init = LynkcoBridgeHandler.class.getDeclaredMethod("initializeAuthentication");
        init.setAccessible(true);
        init.invoke(account);
        assertEquals(ThingStatus.OFFLINE, bridge.getStatus());
        assertEquals(ThingStatusDetail.COMMUNICATION_ERROR, bridge.getStatusInfo().getStatusDetail());
        assertFalse(bridge.getProperties().containsKey("codeVerifier"));
        account.authenticatedRequestSucceeded();
        assertEquals(ThingStatus.ONLINE, bridge.getStatus());
    }
}
