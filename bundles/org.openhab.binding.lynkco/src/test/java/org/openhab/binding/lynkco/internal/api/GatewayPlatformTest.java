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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.openhab.binding.lynkco.internal.LynkcoBindingConstants.*;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Evs.ChargerStatusData.ChargerConnectionStatus;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Evs.ChargerStatusData.ChargerState;

/**
 * Tests gateway request signing paths.
 *
 * @author Jan Gustafsson - Initial contribution
 */
@NonNullByDefault
public class GatewayPlatformTest {

    private static final String VIN = "TESTVIN";

    @Test
    public void gatewayHeadersMatchCurrentOfficialAppProfile() {
        assertEquals("2.67.0", GATEWAY_APP_VERSION);
        assertEquals("8455", GATEWAY_APP_BUILD_NUMBER);
    }

    @Test
    public void climateStartOmitsOptionalLegacyLevelParameter() {
        assertEquals("auto_conditioning_start?temp=22", GatewayPlatform.climateStartCommand(22));
    }

    @Test
    public void signaturePathExcludesClimateQueryParameters() {
        String url = GATEWAY_COMMAND_BASE + "/vehicle/" + VIN + "/command/auto_conditioning_start?temp=22&level=2";

        assertEquals("/vehicle/TESTVIN/command/auto_conditioning_start", GatewayPlatform.signaturePath(url));
    }

    @Test
    public void signaturePathExcludesChargeLimitQueryParameter() {
        String url = GATEWAY_COMMAND_BASE + "/vehicle/" + VIN + "/command/set_charge_limit?percent=80";

        assertEquals("/vehicle/TESTVIN/command/set_charge_limit", GatewayPlatform.signaturePath(url));
    }

    @Test
    public void signaturePathKeepsNonGatewayBasePath() {
        String url = GATEWAY_IAM_BASE + "/validate-session";

        assertEquals("/mobile-app/iamservice/v1/validate-session", GatewayPlatform.signaturePath(url));
    }

    @Test
    public void chargingStatusMapsToConnectionWithoutSubstringGuessing() {
        assertEquals(ChargerConnectionStatus.CHARGER_CONNECTION_CONNECTED_WITH_POWER,
                GatewayPlatform.chargerConnectionStatus("CHARGING"));
        assertEquals(ChargerConnectionStatus.CHARGER_CONNECTION_CONNECTED_WITH_POWER,
                GatewayPlatform.chargerConnectionStatus("FAST_CHARGING"));
        assertEquals(ChargerConnectionStatus.CHARGER_CONNECTION_CONNECTED_WITH_POWER,
                GatewayPlatform.chargerConnectionStatus("OUTPUTTING"));
        assertEquals(ChargerConnectionStatus.CHARGER_CONNECTION_CONNECTED_WITHOUT_POWER,
                GatewayPlatform.chargerConnectionStatus("CONNECTED_WITHOUT_POWER"));
        assertEquals(ChargerConnectionStatus.CHARGER_CONNECTION_CONNECTED_WITHOUT_POWER,
                GatewayPlatform.chargerConnectionStatus("FULLY_CHARGED"));
        assertEquals(ChargerConnectionStatus.CHARGER_CONNECTION_POWER_AVAILABLE_BUT_NOT_ACTIVATED,
                GatewayPlatform.chargerConnectionStatus("POWER_AVAILABLE_BUT_NOT_ACTIVATED"));
        assertEquals(ChargerConnectionStatus.CHARGER_CONNECTION_POWER_AVAILABLE_BUT_NOT_ACTIVATED,
                GatewayPlatform.chargerConnectionStatus("READY_TO_CHARGE"));
        assertEquals(ChargerConnectionStatus.CHARGER_CONNECTION_DISCONNECTED,
                GatewayPlatform.chargerConnectionStatus("DISCONNECTED"));
        assertEquals(ChargerConnectionStatus.CHARGER_CONNECTION_FAULT,
                GatewayPlatform.chargerConnectionStatus("ERROR"));
        assertEquals(ChargerConnectionStatus.CHARGER_CONNECTION_UNSPECIFIED,
                GatewayPlatform.chargerConnectionStatus("NEW_FUTURE_STATE"));
    }

    @Test
    public void chargingStatusMapsToOperationalState() {
        assertEquals(ChargerState.CHARGER_STATE_CHARGN, GatewayPlatform.chargerState("CHARGING"));
        assertEquals(ChargerState.CHARGER_STATE_CHARGN, GatewayPlatform.chargerState("FAST_CHARGING"));
        assertEquals(ChargerState.CHARGER_STATE_PRE_STRT, GatewayPlatform.chargerState("READY_TO_CHARGE"));
        assertEquals(ChargerState.CHARGER_STATE_PRE_STRT,
                GatewayPlatform.chargerState("POWER_AVAILABLE_BUT_NOT_ACTIVATED"));
        assertEquals(ChargerState.CHARGER_STATE_ALRM, GatewayPlatform.chargerState("ERROR"));
        assertEquals(ChargerState.CHARGER_STATE_IDLE, GatewayPlatform.chargerState("FULLY_CHARGED"));
        assertEquals(ChargerState.CHARGER_STATE_IDLE, GatewayPlatform.chargerState("DISCONNECTED"));
        assertEquals(ChargerState.CHARGER_STATE_UNSPECIFIED, GatewayPlatform.chargerState(null));
    }

    @Test
    public void gatewayChargeActionIsNormalizedButNotTreatedAsChargingState() {
        assertEquals("STOP", GatewayPlatform.normalizeChargeAction(" stop "));
        assertEquals("START", GatewayPlatform.normalizeChargeAction("start"));
        assertEquals("", GatewayPlatform.normalizeChargeAction(null));
    }

    @Test
    public void remainingChargingTimePlaceholderIsNotAnEstimate() {
        assertEquals(-1, GatewayPlatform.remainingChargingTime(2047.0));
        assertEquals(380, GatewayPlatform.remainingChargingTime(380.0));
        assertEquals(0, GatewayPlatform.remainingChargingTime(null));
    }

    @Test
    public void gatewayClimateStatusRecognizesActiveModesReportedByVehicle() {
        assertTrue(GatewayPlatform.climateActive("ACTIVE"));
        assertTrue(GatewayPlatform.climateActive("ACTIVE_HEATING"));
        assertTrue(GatewayPlatform.climateActive(" active_cooling "));
        assertFalse(GatewayPlatform.climateActive("INACTIVE"));
        assertFalse(GatewayPlatform.climateActive(""));
        assertFalse(GatewayPlatform.climateActive(null));
    }

    @Test
    void unreportedOpeningStateIsNotOpen() {
        assertEquals("C", GatewayPlatform.contact("CLOSED", "C", "O"));
        assertEquals("O", GatewayPlatform.contact("OPEN", "C", "O"));
        assertEquals("", GatewayPlatform.contact("UNKNOWN", "C", "O"));
        assertEquals("", GatewayPlatform.contact(null, "C", "O"));
        assertEquals(Boolean.TRUE, GatewayPlatform.lidOpen("OPEN"));
        assertEquals(Boolean.FALSE, GatewayPlatform.lidOpen("CLOSED"));
        assertNull(GatewayPlatform.lidOpen(null));
    }
}
