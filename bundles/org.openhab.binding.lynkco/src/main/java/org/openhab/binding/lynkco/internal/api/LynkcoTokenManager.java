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

import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.api.ContentResponse;
import org.eclipse.jetty.client.api.Request;
import org.eclipse.jetty.client.util.StringContentProvider;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpMethod;
import org.openhab.core.thing.Thing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * The {@link LynkcoTokenManager} class handles tokens for the Lynk & Co API
 *
 * @author Jan Gustafsson - Initial contribution
 */
@NonNullByDefault
public class LynkcoTokenManager {
    private final Logger logger = LoggerFactory.getLogger(LynkcoTokenManager.class);
    private final Thing thing;
    private final HttpClient httpClient;
    private final ReentrantLock cccTokenLock = new ReentrantLock();

    // Property keys for storing tokens
    private static final String PROPERTY_CCC_TOKEN = "cccToken";
    private static final String PROPERTY_ACCESS_TOKEN = "accessToken";
    private static final String PROPERTY_REFRESH_TOKEN = "refreshToken";
    private static final String PROPERTY_USER_ID = "userId";
    private static final String PROPERTY_DEVICE_UUID = "deviceUuid";

    private static final String TOKEN_URL = "https://login.lynkco.com/dc6c7c0c-5ba7-414a-a7d1-d62ca1f73d13/b2c_1a_signin_mfa/oauth2/v2.0/token";

    // Cache fields
    private @Nullable String cachedCccToken;
    private @Nullable String cachedAccessToken;
    private @Nullable String cachedRefreshToken;
    private @Nullable String cachedUserId;
    private @Nullable Long cachedTokenExpiration;
    private @Nullable Long cachedAccessTokenExpiration;

    public LynkcoTokenManager(Thing thing, HttpClient httpClient) {
        this.thing = thing;
        this.httpClient = httpClient;
        loadTokensFromProperties();
    }

    public void updateTokens(String authToken, String refreshToken) throws LynkcoApiException {
        try {
            cccTokenLock.lock();

            // First update the access and refresh tokens
            updateToken(PROPERTY_ACCESS_TOKEN, authToken);
            updateToken(PROPERTY_REFRESH_TOKEN, refreshToken);

            // Then get a new CCC token using the auth token
            String cccToken = sendDeviceLogin(authToken);
            if (cccToken != null) {
                updateToken(PROPERTY_CCC_TOKEN, cccToken);
                loadTokensFromProperties();
            } else {
                clearTokens();
                throw new LynkcoApiException("Failed to obtain CCC token after updating tokens",
                        LynkcoApiException.ErrorType.AUTHENTICATION_FAILED);
            }
        } finally {
            cccTokenLock.unlock();
        }
    }

    /**
     * Check if we have a valid refresh token
     *
     * @return true if refresh token exists and is not null
     */
    public boolean hasValidRefreshToken() {
        String refreshToken = cachedRefreshToken != null ? cachedRefreshToken
                : thing.getProperties().get(PROPERTY_REFRESH_TOKEN);
        return refreshToken != null && !refreshToken.isBlank();
    }

    /**
     * Refresh tokens using the stored refresh token
     *
     * @throws LynkcoApiException retains the distinction between rejected credentials and network failures
     */
    public void refreshTokens() throws LynkcoApiException {
        cccTokenLock.lock();
        try {
            refreshOAuthTokens();
        } finally {
            cccTokenLock.unlock();
        }
    }

    private void loadTokensFromProperties() {
        cachedCccToken = thing.getProperties().get(PROPERTY_CCC_TOKEN);
        cachedAccessToken = thing.getProperties().get(PROPERTY_ACCESS_TOKEN);
        cachedRefreshToken = thing.getProperties().get(PROPERTY_REFRESH_TOKEN);
        cachedUserId = thing.getProperties().get(PROPERTY_USER_ID);

        if (cachedCccToken != null) {
            try {
                String payload = decodeJwtToken(cachedCccToken);
                JsonObject jsonPayload = JsonParser.parseString(payload).getAsJsonObject();
                cachedTokenExpiration = jsonPayload.get("exp").getAsLong();
                logger.debug("loadTokensFromProperties: cachedTokenExpiration: {}", cachedTokenExpiration);
            } catch (Exception e) {
                logger.debug("Could not decode cached token expiration: {}", e.getMessage());
                cachedTokenExpiration = null;
            }
        }

        if (cachedAccessToken != null) {
            try {
                JsonObject jsonPayload = decodeJwtClaims(cachedAccessToken);
                cachedAccessTokenExpiration = jsonPayload.get("exp").getAsLong();
                logger.debug("loadTokensFromProperties: cachedAccessTokenExpiration: {}", cachedAccessTokenExpiration);
            } catch (Exception e) {
                logger.debug("Could not decode cached access token expiration: {}", e.getMessage());
                cachedAccessTokenExpiration = null;
            }
        }
    }

    /**
     * Decode the claims (payload) of a JWT into a {@link JsonObject}.
     *
     * @param token a JWT
     * @return the decoded claims object (empty object if the token is null/invalid)
     */
    private JsonObject decodeJwtClaims(@Nullable String token) {
        String payload = decodeJwtToken(token);
        if (payload.isEmpty()) {
            return new JsonObject();
        }
        return JsonParser.parseString(payload).getAsJsonObject();
    }

    private String decodeJwtToken(@Nullable String token) {
        if (token != null) {
            String[] parts = token.split("\\.");
            if (parts.length < 2) {
                throw new IllegalArgumentException("Invalid JWT token format");
            }

            String payload = parts[1];
            while (payload.length() % 4 != 0) {
                payload += "=";
            }

            byte[] decodedBytes = Base64.getUrlDecoder().decode(payload);
            return new String(decodedBytes);
        } else {
            logger.debug("token is null");
            return "";
        }
    }

    private boolean isTokenExpired(@Nullable String token) {
        if (token != null && cachedTokenExpiration != null) {
            Long cachedTokenExpiration2 = cachedTokenExpiration;
            Long now = Instant.now().getEpochSecond();
            boolean isExpired = now > cachedTokenExpiration2;
            if (isExpired) {
                logger.debug("CCC token has expired. Cached expiration: {}, Now: {}", cachedTokenExpiration2, now);
            } else {
                logger.trace("Cached expiration: {}, Now: {}", cachedTokenExpiration2, now);
            }
            return isExpired;
        }
        return true;
    }

    public @Nullable String getCccToken() throws LynkcoApiException {
        try {
            cccTokenLock.lock();

            if (cachedCccToken != null && !isTokenExpired(cachedCccToken)) {
                return cachedCccToken;
            }

            // Ensure OAuth tokens are fresh, then exchange the access token for a CCC token
            String accessToken = refreshOAuthTokens();
            String cccToken = sendDeviceLogin(accessToken);
            if (cccToken != null) {
                logger.debug("Refreshed CCC token");
                updateToken(PROPERTY_CCC_TOKEN, cccToken);
                loadTokensFromProperties();
                return cccToken;
            }
            logger.error("New CCC token is null, please re-authenticate");
            throw new LynkcoApiException("Token has expired, please re-authenticate",
                    LynkcoApiException.ErrorType.AUTHENTICATION_REQUIRED);
        } finally {
            cccTokenLock.unlock();
        }
    }

    /**
     * Returns a valid OAuth access token for use with the modern signed gateway, refreshing
     * the token set if the cached access token has expired.
     *
     * @return a valid access token, or null if it could not be obtained
     */
    public @Nullable String getAccessToken() throws LynkcoApiException {
        try {
            cccTokenLock.lock();

            if (cachedAccessToken != null && !isAccessTokenExpired()) {
                return cachedAccessToken;
            }

            return refreshOAuthTokens();
        } finally {
            cccTokenLock.unlock();
        }
    }

    private boolean isAccessTokenExpired() {
        Long exp = cachedAccessTokenExpiration;
        if (exp == null) {
            return true;
        }
        return Instant.now().getEpochSecond() > exp;
    }

    /**
     * @return the {@code snowflakeId} claim from the access token, used both as the gateway
     *         {@code X-CustomerId} header and as the secret for request signing
     */
    public @Nullable String getSnowflakeId() {
        try {
            JsonObject claims = decodeJwtClaims(cachedAccessToken);
            if (claims.has("snowflakeId")) {
                return claims.get("snowflakeId").getAsString();
            }
        } catch (Exception e) {
            logger.debug("Could not extract snowflakeId from access token: {}", e.getMessage());
        }
        return null;
    }

    /**
     * @return the {@code customerNumber} claim from the access token, used as the gateway
     *         {@code X-CustomerNumber} header
     */
    public @Nullable String getCustomerNumber() {
        try {
            JsonObject claims = decodeJwtClaims(cachedAccessToken);
            if (claims.has("customerNumber")) {
                return claims.get("customerNumber").getAsString();
            }
        } catch (Exception e) {
            logger.debug("Could not extract customerNumber from access token: {}", e.getMessage());
        }
        return null;
    }

    /**
     * Returns a stable device UUID for this bridge, used as the gateway {@code X-DeviceId} header
     * and for device login. Generated once and persisted as a thing property.
     *
     * @return the device UUID
     */
    public String getDeviceUuid() {
        String deviceUuid = thing.getProperties().get(PROPERTY_DEVICE_UUID);
        if (deviceUuid == null || deviceUuid.isEmpty()) {
            deviceUuid = UUID.randomUUID().toString();
            thing.setProperty(PROPERTY_DEVICE_UUID, deviceUuid);
        }
        return deviceUuid;
    }

    /**
     * Refresh the OAuth access and refresh tokens using the stored refresh token. This is shared
     * by both platforms; the CCC-specific {@code cccToken} is obtained separately (see
     * {@link #getCccToken()}) so that gateway-only vehicles are not affected if the legacy CCC
     * device-login is unavailable.
     *
     * @return the new access token
     */
    private String refreshOAuthTokens() throws LynkcoApiException {
        String refreshToken = cachedRefreshToken != null ? cachedRefreshToken
                : thing.getProperties().get(PROPERTY_REFRESH_TOKEN);

        if (refreshToken == null || refreshToken.isBlank()) {
            logger.error("Refresh token is null, re-authenticate");
            throw new LynkcoApiException("Token has expired, please re-authenticate",
                    LynkcoApiException.ErrorType.AUTHENTICATION_REQUIRED);
        }

        try {
            // Prepare headers
            Request request = httpClient.newRequest(TOKEN_URL).method(HttpMethod.POST)
                    .agent("LynkCo/3016 CFNetwork/1492.0.1 Darwin/23.3.0").header(HttpHeader.ACCEPT, "application/json")
                    .header(HttpHeader.CONTENT_TYPE, "application/x-www-form-urlencoded")
                    .header(HttpHeader.ACCEPT_ENCODING, "gzip, deflate, br").param("refresh_token", refreshToken)
                    .param("grant_type", "refresh_token");

            ContentResponse response = request.send();

            if (response.getStatus() == 200) {
                JsonObject tokens = JsonParser.parseString(response.getContentAsString()).getAsJsonObject();

                String accessToken = tokens.has("access_token") && !tokens.get("access_token").isJsonNull()
                        ? tokens.get("access_token").getAsString()
                        : null;
                if (accessToken == null || accessToken.isBlank()) {
                    throw new LynkcoApiException("Token response contains no access token; please re-authenticate",
                            LynkcoApiException.ErrorType.AUTHENTICATION_FAILED);
                }
                // OAuth may omit a rotated refresh token: retain the existing token in that case.
                if (tokens.has("refresh_token") && !tokens.get("refresh_token").isJsonNull()) {
                    String replacement = tokens.get("refresh_token").getAsString();
                    if (!replacement.isBlank()) {
                        updateToken(PROPERTY_REFRESH_TOKEN, replacement);
                    }
                }
                updateToken(PROPERTY_ACCESS_TOKEN, accessToken);
                loadTokensFromProperties();
                return accessToken;
            }
            int status = response.getStatus();
            String error = "";
            if (status == 400) {
                try {
                    JsonObject body = JsonParser.parseString(response.getContentAsString()).getAsJsonObject();
                    if (body.has("error") && !body.get("error").isJsonNull()) {
                        error = body.get("error").getAsString();
                    }
                } catch (RuntimeException e) {
                    // A proxy's non-JSON error page is not evidence that credentials are invalid.
                }
            }
            if (status == 401 || status == 403 || "invalid_grant".equals(error) || "invalid_token".equals(error)) {
                throw new LynkcoApiException("Token refresh rejected; please re-authenticate",
                        LynkcoApiException.ErrorType.REFRESH_TOKEN_EXPIRED);
            }
            throw new LynkcoApiException("Token refresh temporarily failed (HTTP " + status + ")",
                    LynkcoApiException.ErrorType.NETWORK_ERROR);
        } catch (LynkcoApiException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LynkcoApiException("Token refresh interrupted", LynkcoApiException.ErrorType.NETWORK_ERROR);
        } catch (Exception e) {
            // Never discard refresh credentials because of timeouts, rate limits or server outages.
            throw new LynkcoApiException("Token refresh request failed", LynkcoApiException.ErrorType.NETWORK_ERROR);
        }
    }

    private @Nullable String sendDeviceLogin(String accessToken) throws LynkcoApiException {
        try {
            JsonObject data = new JsonObject();
            data.addProperty("deviceUuid", UUID.randomUUID().toString());
            data.addProperty("isLogin", true);

            Request request = httpClient
                    .newRequest("https://iam-service-prod.westeurope.cloudapp.azure.com/validate-session")
                    .method(HttpMethod.POST).header("user-agent", "LynkCo/3016 CFNetwork/1492.0.1 Darwin/23.3.0")
                    .header("accept", "application/json").header("content-type", "application/json")
                    .header("Accept-Encoding", "gzip, deflate, br").header("Connection", "keep-alive")
                    .header("X-Auth-Token", accessToken).header("api-version", "1")
                    .content(new StringContentProvider(data.toString()));

            ContentResponse response = request.send();

            if (response.getStatus() == 200) {
                JsonObject responseJson = JsonParser.parseString(response.getContentAsString()).getAsJsonObject();
                return responseJson.get("cccToken").getAsString();
            } else {
                logger.error("Failed to send device login, status: {}, response: {}", response.getStatus(),
                        response.getContentAsString());
                return null;
            }
        } catch (Exception e) {
            throw new LynkcoApiException("Error in device login: " + e.getMessage(),
                    LynkcoApiException.ErrorType.NETWORK_ERROR);
        }
    }

    public @Nullable String getUserId(String cccToken, String vin) throws LynkcoApiException {
        if (cachedUserId != null) {
            return cachedUserId;
        }

        try {
            Request request = httpClient.newRequest(
                    "https://delegated-driver-tls.aion.connectedcar.cloud/delegated-driver/api/delegateddriver/v1/vehicle/"
                            + vin + "/drivers")
                    .method(HttpMethod.GET).header("accept", "application/json")
                    .header("content-type", "application/json").header("Authorization", "Bearer " + cccToken);

            ContentResponse response = request.send();

            if (response.getStatus() == 200) {
                JsonObject responseJson = JsonParser.parseString(response.getContentAsString()).getAsJsonObject();
                if (responseJson.has("drivers") && responseJson.get("drivers").getAsJsonArray().size() > 0) {
                    String userId = responseJson.get("drivers").getAsJsonArray().get(0).getAsJsonObject().get("userId")
                            .getAsString();
                    updateToken(PROPERTY_USER_ID, userId);
                    return userId;
                } else {
                    logger.error("No drivers found in response");
                }
            } else {
                logger.error("Failed to get user id, status: {}, response: {}", response.getStatus(),
                        response.getContentAsString());
            }
        } catch (Exception e) {
            throw new LynkcoApiException("Error getting user ID: " + e.getMessage(),
                    LynkcoApiException.ErrorType.NETWORK_ERROR);
        }
        return null;
    }

    private void updateToken(String key, String value) {
        // Update both cache and properties
        logger.debug("updateToken key: {}", key);
        switch (key) {
            case PROPERTY_CCC_TOKEN:
                cachedCccToken = value;
                break;
            case PROPERTY_ACCESS_TOKEN:
                cachedAccessToken = value;
                break;
            case PROPERTY_REFRESH_TOKEN:
                cachedRefreshToken = value;
                break;
            case PROPERTY_USER_ID:
                cachedUserId = value;
                break;
        }
        thing.setProperty(key, value);
    }

    private void clearTokens() {
        // Clear properties
        logger.debug("clearTokens");
        Map<String, String> properties = new HashMap<>(thing.getProperties());
        properties.remove(PROPERTY_CCC_TOKEN);
        properties.remove(PROPERTY_ACCESS_TOKEN);
        properties.remove(PROPERTY_REFRESH_TOKEN);
        // Don't clear user ID as it doesn't typically change
        thing.setProperties(properties);

        // Clear cache
        cachedCccToken = null;
        cachedAccessToken = null;
        cachedRefreshToken = null;
        cachedTokenExpiration = null;
        cachedAccessTokenExpiration = null;
    }
}
