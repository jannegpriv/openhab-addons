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

import static org.openhab.binding.lynkco.internal.LynkcoBindingConstants.*;
import static org.openhab.core.library.unit.MetricPrefix.KILO;
import static org.openhab.core.library.unit.SIUnits.*;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.lynkco.internal.LynkcoModel;
import org.openhab.binding.lynkco.internal.LynkcoVehicleConfiguration;
import org.openhab.binding.lynkco.internal.Platform;
import org.openhab.binding.lynkco.internal.api.LynkcoApiException;
import org.openhab.binding.lynkco.internal.api.VehiclePlatform;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Battery;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Bvs;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Climate;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.ElectricStatus;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Evs;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Evs.ChargerStatusData.ChargerState;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Fuel;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Position;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.RecordDTO;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Speed;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Trip;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Vls;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Vms.BulbStatus;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Vms.VehicleStateServiceMaintenance;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Vrs;
import org.openhab.binding.lynkco.internal.dto.LynkcoDTO.Vrs.VehicleTyresStatus;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.OpenClosedType;
import org.openhab.core.library.types.PointType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.Channel;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.binding.BaseThingHandler;
import org.openhab.core.thing.binding.builder.ThingBuilder;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link LynkcoVehicleHandler} is responsible for handling commands, which are
 * sent to one of the channels.
 *
 * @author Jan Gustafsson - Initial contribution
 */
@NonNullByDefault
public class LynkcoVehicleHandler extends BaseThingHandler {

    private final Logger logger = LoggerFactory.getLogger(LynkcoVehicleHandler.class);

    // Channels with no data source on the modern gateway (they exist for the legacy CCC platform).
    // They are removed from gateway vehicles so only gateway-supported channels remain.
    private static final Set<String> GATEWAY_UNSUPPORTED_GROUPS = Set.of(GROUP_MAINTENANCE, GROUP_BULBS, GROUP_SAFETY,
            GROUP_TYRES, GROUP_TRIP, GROUP_SPEED, GROUP_ENGINE_CONTROL);
    private static final Set<String> GATEWAY_UNSUPPORTED_CHANNELS = Set.of(GROUP_BATTERY + "#" + BATTERY_CHARGE,
            GROUP_BATTERY + "#" + BATTERY_HEALTH, GROUP_BATTERY + "#" + BATTERY_VOLTAGE,
            GROUP_BATTERY + "#" + BATTERY_ENERGY, GROUP_BATTERY + "#" + BATTERY_POWER,
            GROUP_CHARGING + "#" + POWER_MODE, GROUP_CLIMATE + "#" + TEMPERATURE_EXTERIOR,
            GROUP_DOORS + "#" + ALARM_STATUS, GROUP_VEHICLE_STATUS + "#" + CHANNEL_KEY_STATUS,
            GROUP_VEHICLE_STATUS + "#" + CHANNEL_USAGE_MODE, GROUP_FUEL + "#" + FUEL_LEVEL_STATUS,
            GROUP_FUEL + "#" + FUEL_CONSUMPTION_LAST);

    private LynkcoVehicleConfiguration config = new LynkcoVehicleConfiguration();
    private Platform platform = Platform.GATEWAY;
    private boolean channelsAdjusted = false;
    // Target temperature (°C, 16-28) sent to the gateway when starting pre-conditioning. Settable via
    // the climate-control#target-temp channel; initialised once from the vehicle's reported value.
    private int targetTempCelsius = 22;
    private boolean targetTempInitialized = false;
    private boolean preClimateActive = false;
    private long currentIntervalSeconds = -1;
    private boolean locationRefreshUnavailable = false;
    private @Nullable ScheduledFuture<?> refreshJob;
    private @Nullable ScheduledFuture<?> instantUpdate;
    private final List<ScheduledFuture<?>> commandRefreshes = new ArrayList<>();

    public LynkcoVehicleHandler(Thing thing) {
        super(thing);
    }

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        logger.debug("Command received: {} on channelID: {}", command, channelUID);

        if (CHANNEL_STATUS.equals(channelUID.getId()) || command instanceof RefreshType) {
            updateNow();
            return;
        }

        switch (channelUID.getId()) {
            case GROUP_CLIMATE_CONTROL + "#" + CHANNEL_PRECLIMATE:
                if (command instanceof OnOffType) {
                    actionClimate(command == OnOffType.ON, 2, 30);
                }
                break;

            case GROUP_ENGINE_CONTROL + "#" + CHANNEL_ENGINE_START:
                if (command instanceof OnOffType) {
                    actionEngine(command == OnOffType.ON, 15);
                }
                break;

            case GROUP_DOORS_CONTROL + "#" + CHANNEL_DOOR_LOCK:
                if (command instanceof OnOffType) {
                    actionDoors(command == OnOffType.ON);
                }
                break;

            // Flash/honk are fire-and-forget: they change no polled state, so skip the refresh.
            case GROUP_LIGHTS_CONTROL + "#" + CHANNEL_LIGHT_FLASH:
                if (command instanceof OnOffType) {
                    actionHonkBlink(false, command == OnOffType.ON);
                }
                return;

            case GROUP_HORN_CONTROL + "#" + CHANNEL_HORN:
                if (command instanceof OnOffType) {
                    actionHonkBlink(command == OnOffType.ON, false);
                }
                return;

            case GROUP_HORN_CONTROL + "#" + CHANNEL_HONK_FLASH:
                if (command == OnOffType.ON) {
                    actionHonkBlink(true, true);
                }
                return;

            case GROUP_CLIMATE_CONTROL + "#" + CHANNEL_VENTILATE:
                if (command instanceof OnOffType) {
                    actionVentilate(command == OnOffType.ON);
                }
                break;

            case GROUP_CLIMATE_CONTROL + "#" + CLIMATE_TARGET_TEMP:
                Integer temp = null;
                if (command instanceof QuantityType<?> quantity) {
                    temp = quantity.intValue();
                } else if (command instanceof DecimalType decimal) {
                    temp = decimal.intValue();
                }
                if (temp != null) {
                    // Clamp to the gateway-supported range and remember it for the next pre-conditioning
                    // start; if pre-conditioning is already running, re-apply it with the new target.
                    targetTempCelsius = Math.max(16, Math.min(28, temp));
                    targetTempInitialized = true;
                    updateState(channelUID, new QuantityType<>(targetTempCelsius, CELSIUS));
                    if (preClimateActive) {
                        actionClimate(true, 2, 30);
                    }
                }
                break;

            case GROUP_CHARGING_CONTROL + "#" + CHANNEL_CHARGE_LIMIT:
                if (command instanceof QuantityType<?> quantity) {
                    actionChargeLimit(quantity.intValue());
                } else if (command instanceof DecimalType decimal) {
                    actionChargeLimit(decimal.intValue());
                }
                break;

            case GROUP_CHARGING_CONTROL + "#" + CHANNEL_CHARGING_START_STOP:
                if (command instanceof OnOffType) {
                    actionCharging(command == OnOffType.ON);
                }
                break;

            case GROUP_HEATERS_CONTROL + "#" + CHANNEL_HEATER_SEAT_DRIVER:
            case GROUP_HEATERS_CONTROL + "#" + CHANNEL_HEATER_SEAT_PASSENGER:
            case GROUP_HEATERS_CONTROL + "#" + CHANNEL_HEATER_SEAT_REAR_LEFT:
            case GROUP_HEATERS_CONTROL + "#" + CHANNEL_HEATER_SEAT_REAR_CENTER:
            case GROUP_HEATERS_CONTROL + "#" + CHANNEL_HEATER_SEAT_REAR_RIGHT:
            case GROUP_HEATERS_CONTROL + "#" + CHANNEL_HEATER_STEERING_WHEEL:
                if (command instanceof OnOffType) {
                    actionHeater(channelUID.getIdWithoutGroup(), command == OnOffType.ON);
                }
                break;

            case GROUP_SUNROOF_CONTROL + "#" + CHANNEL_SUNROOF:
                if (command instanceof OnOffType) {
                    actionSunroof(command == OnOffType.ON);
                }
                break;

            case GROUP_GLOVEBOX_CONTROL + "#" + CHANNEL_GLOVEBOX_UNLOCK:
                if (command == OnOffType.ON) {
                    actionGloveboxUnlock();
                }
                break;
        }
        scheduleCommandRefresh();
    }

    @Override
    public void initialize() {
        scheduler.execute(() -> {
            Map<String, String> properties = refreshProperties();
            updateProperties(properties);
        });

        config = getConfigAs(LynkcoVehicleConfiguration.class);

        if (config.vin.isEmpty() || config.refresh < 0) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR, "VIN is missing.");
            return;
        }

        channelsAdjusted = false;
        String platformProperty = thing.getProperties().get(PROPERTY_PLATFORM);
        if (!config.platform.isBlank()) {
            // Explicit user override takes precedence
            platform = Platform.fromString(config.platform);
        } else if (platformProperty != null) {
            // Auto-detected platform from discovery
            platform = Platform.fromString(platformProperty);
        } else {
            platform = Platform.GATEWAY;
        }
        logger.debug("Vehicle {} using platform {}", config.vin, platform);

        updateStatus(ThingStatus.UNKNOWN);
        startAutomaticRefresh();
    }

    @Override
    public void dispose() {
        stopAutomaticRefresh();
        commandRefreshes.forEach(f -> f.cancel(true));
        commandRefreshes.clear();
    }

    public void actionClimate(boolean start, int climateLevel, int durationInMinutes) {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        try {
            if (start) {
                api.startClimate(config.vin, targetTempCelsius, climateLevel, durationInMinutes);
            } else {
                api.stopClimate(config.vin);
            }
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to control climate: {}", e.getMessage());
        }
    }

    public void actionEngine(boolean start, int durationInMinutes) {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        try {
            if (start) {
                api.startEngine(config.vin, durationInMinutes);
            } else {
                api.stopEngine(config.vin);
            }
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to control engine: {}", e.getMessage());
        }
    }

    public void actionDoors(boolean lock) {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        try {
            if (lock) {
                api.lockDoors(config.vin);
            } else {
                api.unlockDoors(config.vin);
            }
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to control doors: {}", e.getMessage());
        }
    }

    public void actionHonkBlink(boolean honk, boolean blink) {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        try {
            if (honk && blink) {
                api.startHonkFlash(config.vin);
            } else if (honk) {
                api.startHonk(config.vin);
            } else if (blink) {
                api.startFlashLights(config.vin);
            }
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to control honk/blink: {}", e.getMessage());
        }
    }

    public void actionVentilate(boolean start) {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        try {
            if (start) {
                api.startVentilation(config.vin);
            } else {
                api.stopVentilation(config.vin);
            }
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to control ventilation: {}", e.getMessage());
        }
    }

    public void actionChargeLimit(int percent) {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        try {
            api.setChargeLimit(config.vin, percent);
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to set charge limit: {}", e.getMessage());
        }
    }

    public void actionCharging(boolean start) {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        try {
            if (start) {
                api.startCharging(config.vin);
            } else {
                api.stopCharging(config.vin);
            }
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to control charging: {}", e.getMessage());
        }
    }

    public void actionLockGlovebox(String pin) {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        try {
            api.lockGlovebox(config.vin, pin);
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to lock glovebox: {}", e.getMessage());
        }
    }

    public void actionHeater(String channelId, boolean on) {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        String heaterName = heaterNameForChannel(channelId);
        if (heaterName == null) {
            logger.debug("Unknown heater channel {}", channelId);
            return;
        }
        try {
            List<String> heaters = List.of(heaterName);
            if (on) {
                api.startHeaters(config.vin, heaters);
            } else {
                api.stopHeaters(config.vin, heaters);
            }
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to control heater: {}", e.getMessage());
        }
    }

    public void actionSunroof(boolean open) {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        try {
            if (open) {
                api.openSunroof(config.vin);
            } else {
                api.closeSunroof(config.vin);
            }
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to control sunroof: {}", e.getMessage());
        }
    }

    public void actionGloveboxUnlock() {
        VehiclePlatform api = getPlatform();
        if (api == null) {
            logger.debug("api is null");
            return;
        }
        try {
            api.unlockGlovebox(config.vin);
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            logger.warn("Failed to unlock glovebox: {}", e.getMessage());
        }
    }

    private @Nullable String heaterNameForChannel(String channelId) {
        switch (channelId) {
            case CHANNEL_HEATER_SEAT_DRIVER:
                return HEATER_NAME_DRIVER_SEAT;
            case CHANNEL_HEATER_SEAT_PASSENGER:
                return HEATER_NAME_PASSENGER_SEAT;
            case CHANNEL_HEATER_SEAT_REAR_LEFT:
                return HEATER_NAME_REAR_LEFT_SEAT;
            case CHANNEL_HEATER_SEAT_REAR_CENTER:
                return HEATER_NAME_REAR_CENTER_SEAT;
            case CHANNEL_HEATER_SEAT_REAR_RIGHT:
                return HEATER_NAME_REAR_RIGHT_SEAT;
            case CHANNEL_HEATER_STEERING_WHEEL:
                return HEATER_NAME_STEERING_WHEEL;
            default:
                return null;
        }
    }

    // Faster polling interval (seconds) used while the vehicle is being driven.
    private static final long DRIVING_INTERVAL_SECONDS = 60;
    // Time (ms) for the car to push a fresh position after request_location before we fetch state.
    private static final long LOCATION_PUSH_WAIT_MILLIS = 6000;

    private void pollVehicleData() {
        try {
            VehiclePlatform api = getPlatform();
            if (api == null) {
                updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.BRIDGE_OFFLINE, "Bridge is offline.");
                return;
            }
            requestFreshLocation(api);
            LynkcoDTO vehicleData = api.fetchVehicleData(config.vin);
            Bridge bridge = getBridge();
            if (bridge != null && bridge.getHandler() instanceof LynkcoBridgeHandler handler) {
                handler.authenticatedRequestSucceeded();
            }
            update(vehicleData);
            // Poll every 60 s while driving (for live position) or while pre-conditioning is active
            // (to track climate state); revert to the configured interval otherwise.
            boolean fastPoll = vehicleData.driveModeActive || vehicleData.record.climate.preClimateActive;
            long desired = fastPoll ? DRIVING_INTERVAL_SECONDS : config.refresh * 60L;
            if (desired != currentIntervalSeconds) {
                scheduleRefresh(desired);
            }
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            updateStatus(ThingStatus.OFFLINE,
                    e.isAuthenticationError() ? ThingStatusDetail.BRIDGE_OFFLINE
                            : ThingStatusDetail.COMMUNICATION_ERROR,
                    e.isAuthenticationError() ? "API authentication required; please re-authenticate."
                            : "Error polling vehicle data.");
        } catch (Exception e) {
            logger.debug("Error polling data for VIN {}", config.vin, e);
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, "Error polling vehicle data.");
        }
    }

    /**
     * Ask the car to push a fresh position before fetching state, so the location updates on every
     * poll instead of only when the car is parked. Rejections (endpoint not supported for this
     * model) disable further attempts until the handler is re-initialized.
     */
    private void requestFreshLocation(VehiclePlatform api) {
        if (!config.forceLocationRefresh || locationRefreshUnavailable) {
            return;
        }
        try {
            api.requestLocationUpdate(config.vin);
            Thread.sleep(LOCATION_PUSH_WAIT_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (LynkcoApiException e) {
            handleApiFailure(e);
            switch (e.getErrorType()) {
                case UNSUPPORTED:
                case API_ERROR:
                    locationRefreshUnavailable = true;
                    logger.warn("Location refresh not accepted for VIN {} ({}), disabling until next initialization",
                            config.vin, e.getMessage());
                    break;
                default:
                    logger.debug("Location refresh failed for VIN {}: {}", config.vin, e.getMessage());
            }
        }
    }

    private void startAutomaticRefresh() {
        scheduleRefresh(config.refresh * 60L);
    }

    private synchronized void scheduleRefresh(long seconds) {
        ScheduledFuture<?> job = this.refreshJob;
        if (job != null) {
            job.cancel(false);
        }
        currentIntervalSeconds = seconds;
        logger.debug("Polling VIN {} every {} s", config.vin, seconds);
        this.refreshJob = scheduler.scheduleWithFixedDelay(this::pollVehicleData, 0, seconds, TimeUnit.SECONDS);
    }

    private void stopAutomaticRefresh() {
        if (refreshJob != null) {
            refreshJob.cancel(true);
            this.refreshJob = null;
        }
        currentIntervalSeconds = -1;
    }

    private synchronized void updateNow() {
        Future<?> localRef = instantUpdate;
        if (localRef == null || localRef.isDone()) {
            instantUpdate = scheduler.schedule(this::pollVehicleData, 0, TimeUnit.SECONDS);
        } else {
            logger.debug("Already waiting for scheduled refresh");
        }
    }

    // Delays (seconds) at which to re-poll after a state-changing command, giving the car time to
    // process it (mirrors the reference integration's 3s/5s/10s retry, here as cumulative offsets).
    private static final long[] COMMAND_REFRESH_DELAYS = { 3, 8, 18 };

    private synchronized void scheduleCommandRefresh() {
        commandRefreshes.forEach(f -> f.cancel(false));
        commandRefreshes.clear();
        for (long delay : COMMAND_REFRESH_DELAYS) {
            commandRefreshes.add(scheduler.schedule(this::pollVehicleData, delay, TimeUnit.SECONDS));
        }
    }

    private void handleApiFailure(LynkcoApiException exception) {
        Bridge bridge = getBridge();
        if (bridge != null && bridge.getHandler() instanceof LynkcoBridgeHandler handler) {
            handler.handleApiFailure(exception);
        }
    }

    private @Nullable VehiclePlatform getPlatform() {
        Bridge bridge = getBridge();
        if (bridge != null) {
            LynkcoBridgeHandler handler = (LynkcoBridgeHandler) bridge.getHandler();
            if (handler != null) {
                return handler.getVehiclePlatform(platform);
            }
        }
        return null;
    }

    private State getValue(String groupId, String channelId, LynkcoDTO dto) {
        switch (groupId) {
            case GROUP_DOORS:
                return getDoorsValue(channelId, dto.shadow.vls, dto.chargeLidOpen);
            case GROUP_DOORS_CONTROL:
                return getDoorsLocksValue(channelId, dto.shadow.vls);
            case GROUP_WINDOWS:
                return getWindowsValue(channelId, dto.shadow.vls);
            case GROUP_ODOMETER:
                return getOdometerValue(channelId, dto.record);
            case GROUP_FUEL:
                return getFuelValue(channelId, dto.record.fuel);
            case GROUP_POSITION:
                return getPositionValue(channelId, dto.record.position);
            case GROUP_BATTERY:
                return getBatteryStatusValue(channelId, dto.record.battery);
            case GROUP_CHARGING:
                return getChargingValue(channelId, dto.record.electricStatus, dto.shadow.evs);
            case GROUP_CHARGING_CONTROL:
                return getChargingControlValue(channelId, dto.record.electricStatus, dto.shadow.evs);
            case GROUP_HEATERS_CONTROL:
                return getHeaterValue(channelId, dto.heaters);
            case GROUP_VEHICLE_INFO:
                return getVehicleInfoValue(channelId, dto);
            case GROUP_CLIMATE:
                return getClimateValue(channelId, dto.record.climate, dto.heaters);
            case GROUP_CLIMATE_CONTROL:
                return getClimateControlValue(channelId, dto.record.climate);
            case GROUP_MAINTENANCE:
                return getMaintenanceValue(channelId, dto.shadow.vms.vehicleStateServiceMaintenance);
            case GROUP_BULBS:
                return getBulbValue(channelId, dto.shadow.vms.bulbStatus);
            case GROUP_SAFETY:
                return getSafetyValue(channelId, dto.shadow.vrs);
            case GROUP_TYRES:
                return getTyreValue(channelId, dto.shadow.vrs.vehicleTyresStatus);
            case GROUP_TRIP:
                return getTripValue(channelId, dto.record.trip);
            case GROUP_VEHICLE_STATUS:
                return getVehicleStatusValue(channelId, dto.shadow.bvs, dto.driveModeActive);
            case GROUP_ENGINE_CONTROL:
                return getEngineStatusValue(channelId, dto.shadow.bvs);
            case GROUP_SPEED:
                return getSpeedValue(channelId, dto.record.speed);
        }
        return UnDefType.UNDEF;
    }

    private void update(@Nullable LynkcoDTO dto) {
        if (dto != null) {
            adjustChannelsForModel(dto);
            // Track pre-conditioning state (for live re-apply of a new target temp) and seed the
            // settable target-temp setpoint once from the vehicle's reported value.
            preClimateActive = dto.record.climate.preClimateActive;
            if (!targetTempInitialized && dto.record.climate.targetTemp >= 16 && dto.record.climate.targetTemp <= 28) {
                targetTempCelsius = (int) Math.round(dto.record.climate.targetTemp);
                targetTempInitialized = true;
            }
            getThing().getChannels().stream().map(Channel::getUID).filter(channelUID -> isLinked(channelUID))
                    .forEach(channelUID -> {
                        String groupId = channelUID.getGroupId();
                        String channelId = channelUID.getIdWithoutGroup();
                        if (groupId != null) {
                            try {
                                State state = getValue(groupId, channelId, dto);
                                logger.trace("Channel: {}, State: {}", channelUID, state);
                                updateState(channelUID, state);

                                // Sync climate control channel with actual state
                                if (PRECLIMATE_ACTIVE.equals(channelId) && groupId.equals(GROUP_CLIMATE)) {
                                    // Create the control channel UID
                                    ChannelUID controlChannelUID = new ChannelUID(getThing().getUID(),
                                            GROUP_CLIMATE_CONTROL, CHANNEL_PRECLIMATE);

                                    // Check if the channel exists and is linked before updating
                                    Channel controlChannel = getThing().getChannel(controlChannelUID);
                                    if (controlChannel != null && isLinked(controlChannelUID)) {
                                        updateState(controlChannelUID, state);
                                    }
                                }
                            } catch (RuntimeException e) {
                                // A single malformed value must not abort updates for the other channels.
                                logger.warn("Failed to update channel {}: {}", channelUID, e.getMessage());
                            }
                        }
                    });

            if (!dto.shadow.evs.chargerStatusData.updatedAt.isEmpty()) {
                updateStatus(ThingStatus.ONLINE);
            } else {
                updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR, "No recent data from vehicle");
            }
        }
    }

    private State getDoorsValue(String channelId, Vls vls, boolean chargeLidOpen) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(vls.doorLocksUpdatedAt);
            case CHARGE_LID:
                return chargeLidOpen ? OpenClosedType.OPEN : OpenClosedType.CLOSED;
            case DOOR_DRIVER:
                return "DOOR_OPEN_STATUS_CLOSED".equals(vls.doorOpenStatusDriver) ? OpenClosedType.CLOSED
                        : OpenClosedType.OPEN;
            case DOOR_PASSENGER:
                return "DOOR_OPEN_STATUS_CLOSED".equals(vls.doorOpenStatusPassenger) ? OpenClosedType.CLOSED
                        : OpenClosedType.OPEN;
            case DOOR_REAR_LEFT:
                return "DOOR_OPEN_STATUS_CLOSED".equals(vls.doorOpenStatusDriverRear) ? OpenClosedType.CLOSED
                        : OpenClosedType.OPEN;
            case DOOR_REAR_RIGHT:
                return "DOOR_OPEN_STATUS_CLOSED".equals(vls.doorOpenStatusPassengerRear) ? OpenClosedType.CLOSED
                        : OpenClosedType.OPEN;
            case HOOD:
                return "ENGINE_HOOD_STATUS_CLOSED".equals(vls.engineHoodStatus) ? OpenClosedType.CLOSED
                        : OpenClosedType.OPEN;
            case TRUNK:
                return "TRUNK_OPEN_STATUS_CLOSED".equals(vls.trunkOpenStatus) ? OpenClosedType.CLOSED
                        : OpenClosedType.OPEN;
            case TANK_FLAP:
                return "TANK_FLAP_CLOSED".equals(vls.tankFlapStatus) ? OpenClosedType.CLOSED : OpenClosedType.OPEN;
            case LOCKS_STATUS:
                return "DOOR_LOCKS_STATUS_LOCKED".equals(vls.doorLocksStatus) ? OnOffType.ON : OnOffType.OFF;
            case ALARM_STATUS:
                return "ALARM_NOT_ACTIVATED".equals(vls.alarmStatusData) ? OnOffType.OFF : OnOffType.ON;
        }
        return UnDefType.UNDEF;
    }

    private State getDoorsLocksValue(String channelId, Vls vls) {
        switch (channelId) {
            case CHANNEL_DOOR_LOCK:
                return "DOOR_LOCKS_STATUS_LOCKED".equals(vls.doorLocksStatus) ? OnOffType.ON : OnOffType.OFF;
        }
        return UnDefType.UNDEF;
    }

    private State getWindowsValue(String channelId, Vls vls) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(vls.windowStatusDriverUpdatedAt);
            case WINDOW_DRIVER:
                return "WINDOW_CLOSED".equals(vls.windowStatusDriver) ? OpenClosedType.CLOSED : OpenClosedType.OPEN;
            case WINDOW_PASSENGER:
                return "WINDOW_CLOSED".equals(vls.windowStatusPassenger) ? OpenClosedType.CLOSED : OpenClosedType.OPEN;
            case WINDOW_REAR_LEFT:
                return "WINDOW_CLOSED".equals(vls.windowStatusDriverRear) ? OpenClosedType.CLOSED : OpenClosedType.OPEN;
            case WINDOW_REAR_RIGHT:
                return "WINDOW_CLOSED".equals(vls.windowStatusPassengerRear) ? OpenClosedType.CLOSED
                        : OpenClosedType.OPEN;
            case SUNROOF:
                return "SUNROOF_CLOSED".equals(vls.sunroofOpenStatus) ? OpenClosedType.CLOSED : OpenClosedType.OPEN;
        }
        return UnDefType.UNDEF;
    }

    private State getOdometerValue(String channelId, RecordDTO record) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(record.odometer.vehicleUpdatedAt);
            case ODOMETER_KM:
                return new QuantityType<>(record.odometer.odometerKm, KILO(METRE));
        }
        return UnDefType.UNDEF;
    }

    private State getFuelValue(String channelId, Fuel fuel) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(fuel.vehicleUpdatedAt);
            case FUEL_LEVEL:
                return new QuantityType<>(fuel.level, Units.LITRE);
            case FUEL_LEVEL_STATUS:
                return new DecimalType(fuel.levelStatus);
            case FUEL_TYPE:
                return new StringType(fuel.fuelType);
            case FUEL_RANGE:
                return new QuantityType<>(fuel.distanceToEmpty, KILO(METRE));
            case FUEL_CONSUMPTION:
                return fuel.averageConsumption != UNDEFINED ? new DecimalType(fuel.averageConsumption / 10)
                        : UnDefType.UNDEF;
            case FUEL_CONSUMPTION_LAST:
                return fuel.averageConsumptionLatestDrivingCycle != UNDEFINED
                        ? new DecimalType(fuel.averageConsumptionLatestDrivingCycle / 10)
                        : UnDefType.UNDEF;
        }
        return UnDefType.UNDEF;
    }

    private State getPositionValue(String channelId, Position position) {
        switch (channelId) {
            case LOCATION:
                // Round coordinates to 6 decimals (~0.1 m); the gateway reports far more digits than
                // are meaningful. Locale.ROOT keeps '.' as the decimal separator PointType requires.
                return new PointType(String.format(Locale.ROOT, "%.6f,%.6f,%d", position.latitude, position.longitude,
                        position.altitude));
            case LOCATION_TRUSTED:
                return OnOffType.from(position.canBeTrusted);
            case LOCATION_ADDRESS:
                return position.address.isEmpty() ? UnDefType.UNDEF : new StringType(position.address);
            case LOCATION_UPDATED:
                ZonedDateTime zdt = ZonedDateTime.parse(position.vehicleUpdatedAt);
                return new DateTimeType(zdt);
        }
        return UnDefType.UNDEF;
    }

    private State getBatteryStatusValue(String channelId, Battery battery) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(battery.vehicleUpdatedAt);
            case BATTERY_CHARGE:
                String stateString = battery.charge;
                ChargerState state = ChargerState.fromString(stateString);
                return new StringType(state.name());
            case BATTERY_CHARGE_LEVEL:
                return new QuantityType<>(battery.chargeLevel, Units.PERCENT);
            case BATTERY_ENERGY:
                return new QuantityType<>(battery.energyLevel, Units.PERCENT);
            case BATTERY_HEALTH:
                return new QuantityType<>(battery.health, Units.PERCENT);
            case BATTERY_POWER:
                return new QuantityType<>(battery.powerLevel, Units.PERCENT);
            case BATTERY_VOLTAGE:
                return new QuantityType<>(battery.voltage, Units.VOLT);
        }
        return UnDefType.UNDEF;
    }

    private State getChargingValue(String channelId, ElectricStatus electricStatus, Evs evs) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(electricStatus.vehicleUpdatedAt);
            case CHARGING_LEVEL:
                return new QuantityType<>(electricStatus.chargeLevel, Units.PERCENT);
            case CHARGING_RANGE:
                return new QuantityType<>(electricStatus.distanceToEmptyOnBatteryOnly, KILO(METRE));
            case CHARGING_TIME:
                return electricStatus.timeToFullyCharged >= 0
                        ? new QuantityType<>(electricStatus.timeToFullyCharged, Units.MINUTE)
                        : UnDefType.UNDEF;
            case CHARGING_POWER:
                return electricStatus.chargingPower >= 0
                        ? new QuantityType<>(electricStatus.chargingPower, KILO(Units.WATT))
                        : UnDefType.UNDEF;
            case CHARGING_AVG_CONSUMPTION:
                return electricStatus.avgConsumption >= 0 ? new DecimalType(electricStatus.avgConsumption)
                        : UnDefType.UNDEF;
            case CHARGING_STATUS:
                return electricStatus.chargingStatus.isEmpty() ? UnDefType.UNDEF
                        : new StringType(electricStatus.chargingStatus);
            case CHARGING_START_STOP_STATUS:
                return electricStatus.startStopStatus.isEmpty() ? UnDefType.UNDEF
                        : new StringType(electricStatus.startStopStatus);
            case CHARGE_SCHEDULE_ENABLED:
                return OnOffType.from(electricStatus.chargeScheduleEnabled);
            case CHARGING_ENERGY:
                return electricStatus.energyKwh >= 0 ? new QuantityType<>(electricStatus.energyKwh, Units.KILOWATT_HOUR)
                        : UnDefType.UNDEF;
            case CHARGER_CONNECTION_STATUS:
                return new StringType(evs.chargerStatusData.chargerConnectionStatus.name());
            case CHARGER_STATE:
                return new StringType(evs.chargerStatusData.chargerState.name());
            case POWER_MODE:
                return new StringType(evs.powermodeStatus);

        }
        return UnDefType.UNDEF;
    }

    /**
     * Remove channels that do not apply to the detected model/propulsion and persist the model and
     * propulsion as thing properties. Runs once per handler lifetime; a no-op for the CCC platform
     * (model unknown) and when nothing needs removing.
     */
    private void adjustChannelsForModel(LynkcoDTO dto) {
        if (channelsAdjusted || dto.model.isEmpty()) {
            return;
        }
        channelsAdjusted = true;

        LynkcoModel model = LynkcoModel.fromCode(dto.model);
        boolean bev = "BEV".equalsIgnoreCase(dto.propulsion);

        Map<String, String> props = new HashMap<>(thing.getProperties());
        props.put(PROPERTY_MODEL, model.getDisplayName());
        props.put(PROPERTY_PROPULSION, dto.propulsion);
        updateProperties(props);

        List<ChannelUID> toRemove = new ArrayList<>();
        for (Channel channel : getThing().getChannels()) {
            String group = channel.getUID().getGroupId();
            String id = channel.getUID().getIdWithoutGroup();
            boolean drop = false;
            // This method only runs for gateway vehicles (model is known), so remove channels the
            // gateway does not provide (they only carry data on the legacy CCC platform).
            if (group != null && (GATEWAY_UNSUPPORTED_GROUPS.contains(group)
                    || GATEWAY_UNSUPPORTED_CHANNELS.contains(group + "#" + id))) {
                drop = true;
            }
            if (bev && (GROUP_FUEL.equals(group) || GROUP_ENGINE_CONTROL.equals(group))) {
                drop = true; // BEV (e.g. 02) has no combustion engine or fuel tank
            }
            if (model == LynkcoModel.LYNKCO_02
                    && (GROUP_SUNROOF_CONTROL.equals(group) || (GROUP_WINDOWS.equals(group) && SUNROOF.equals(id)))) {
                drop = true; // model 02 has no sunroof
            }
            if (model != LynkcoModel.LYNKCO_08 && GROUP_HEATERS_CONTROL.equals(group)
                    && (CHANNEL_HEATER_SEAT_REAR_LEFT.equals(id) || CHANNEL_HEATER_SEAT_REAR_CENTER.equals(id)
                            || CHANNEL_HEATER_SEAT_REAR_RIGHT.equals(id))) {
                drop = true; // rear-seat heaters only on the 08
            }
            if (drop) {
                toRemove.add(channel.getUID());
            }
        }

        if (!toRemove.isEmpty()) {
            ThingBuilder builder = editThing();
            toRemove.forEach(builder::withoutChannel);
            updateThing(builder.build());
            logger.debug("Removed {} channels not applicable to {} ({})", toRemove.size(), model.getDisplayName(),
                    dto.propulsion);
        }
    }

    private State getHeaterValue(String channelId, LynkcoDTO.Heaters heaters) {
        switch (channelId) {
            case CHANNEL_HEATER_SEAT_DRIVER:
                return OnOffType.from(heaters.seatDriver);
            case CHANNEL_HEATER_SEAT_PASSENGER:
                return OnOffType.from(heaters.seatPassenger);
            case CHANNEL_HEATER_SEAT_REAR_LEFT:
                return OnOffType.from(heaters.seatRearLeft);
            case CHANNEL_HEATER_SEAT_REAR_CENTER:
                return OnOffType.from(heaters.seatRearCenter);
            case CHANNEL_HEATER_SEAT_REAR_RIGHT:
                return OnOffType.from(heaters.seatRearRight);
            case CHANNEL_HEATER_STEERING_WHEEL:
                return OnOffType.from(heaters.steeringWheel);
        }
        return UnDefType.UNDEF;
    }

    private State getChargingControlValue(String channelId, ElectricStatus electricStatus, Evs evs) {
        switch (channelId) {
            case CHANNEL_CHARGE_LIMIT:
                return electricStatus.chargeLimit >= 0 ? new QuantityType<>(electricStatus.chargeLimit, Units.PERCENT)
                        : UnDefType.UNDEF;
            case CHANNEL_CHARGING_START_STOP:
                return OnOffType.from(evs.chargerStatusData.chargerState == ChargerState.CHARGER_STATE_CHARGN);
        }
        return UnDefType.UNDEF;
    }

    private State getVehicleInfoValue(String channelId, LynkcoDTO dto) {
        LynkcoDTO.Extras extras = dto.extras;
        switch (channelId) {
            case INFO_MODEL:
                return dto.model.isEmpty() ? UnDefType.UNDEF
                        : new StringType(LynkcoModel.fromCode(dto.model).getDisplayName());
            case INFO_PROPULSION:
                return dto.propulsion.isEmpty() ? UnDefType.UNDEF : new StringType(dto.propulsion);
            case INFO_YEAR:
                return extras.year > 0 ? new DecimalType(extras.year) : UnDefType.UNDEF;
            case INFO_BATTERY_CAPACITY:
                return extras.batteryCapacity >= 0 ? new QuantityType<>(extras.batteryCapacity, Units.KILOWATT_HOUR)
                        : UnDefType.UNDEF;
            case INFO_CHARGER_TYPE:
                return extras.chargerType.isEmpty() ? UnDefType.UNDEF : new StringType(extras.chargerType);
            case INFO_TANK_CAPACITY:
                return extras.tankCapacity >= 0 ? new QuantityType<>(extras.tankCapacity, Units.LITRE)
                        : UnDefType.UNDEF;
            case INFO_WEIGHT:
                return extras.weight >= 0 ? new QuantityType<>(extras.weight, KILOGRAM) : UnDefType.UNDEF;
            case INFO_TOWING_BRAKED:
                return extras.towingBraked >= 0 ? new QuantityType<>(extras.towingBraked, KILOGRAM) : UnDefType.UNDEF;
            case INFO_TOWING_UNBRAKED:
                return extras.towingUnbraked >= 0 ? new QuantityType<>(extras.towingUnbraked, KILOGRAM)
                        : UnDefType.UNDEF;
        }
        return UnDefType.UNDEF;
    }

    private State getClimateValue(String channelId, Climate climate, LynkcoDTO.Heaters heaters) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(climate.vehicleUpdatedAt);
            case TEMPERATURE_EXTERIOR:
                return new QuantityType<>(climate.exteriorTemp.temp, CELSIUS);
            case TEMPERATURE_INTERIOR:
                return new QuantityType<>(climate.interiorTemp.temp, CELSIUS);
            case PRECLIMATE_ACTIVE:
                return OnOffType.from(climate.preClimateActive);
            case CLIMATE_TARGET_TEMP:
                return climate.targetTemp >= 0 ? new QuantityType<>(climate.targetTemp, CELSIUS) : UnDefType.UNDEF;
            case CLIMATE_MAX_TEMP:
                return climate.maxHvacTemp >= 0 ? new QuantityType<>(climate.maxHvacTemp, CELSIUS) : UnDefType.UNDEF;
            case CLIMATE_MIN_TEMP:
                return climate.minHvacTemp >= 0 ? new QuantityType<>(climate.minHvacTemp, CELSIUS) : UnDefType.UNDEF;
            case CLIMATE_STARTED_AT:
                return climate.startedAt.isEmpty() ? UnDefType.UNDEF
                        : new DateTimeType(ZonedDateTime.parse(climate.startedAt));
            case CLIMATE_END_TIME:
                return climate.endTime.isEmpty() ? UnDefType.UNDEF
                        : new DateTimeType(ZonedDateTime.parse(climate.endTime));
            case CLIMATE_DEFROST_ACTIVE:
                return OnOffType.from(heaters.defrost);
        }
        return UnDefType.UNDEF;
    }

    private State getClimateControlValue(String channelId, Climate climate) {
        switch (channelId) {
            case CHANNEL_PRECLIMATE:
                return OnOffType.from(climate.preClimateActive);
            case CLIMATE_TARGET_TEMP:
                return new QuantityType<>(targetTempCelsius, CELSIUS);
        }
        return UnDefType.UNDEF;
    }

    private State getBulbValue(String channelId, BulbStatus status) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(status.updatedAt);
            case DAYTIME_RUNNING:
                return new StringType(status.dayRunningAny);
            case FOG_FRONT:
                return new StringType(status.fogFrontAny);
            case FOG_REAR:
                return new StringType(status.fogRearAny);
            case HIGH_BEAM:
                return new StringType(status.highBeamAny);
            case HIGH_BEAM_LEFT:
                return new StringType(status.highBeamLeft);
            case HIGH_BEAM_RIGHT:
                return new StringType(status.highBeamRight);
            case TURN_LEFT:
                return new StringType(status.leftTurnAny);
            case LOW_BEAM:
                return new StringType(status.lowBeamAny);
            case LOW_BEAM_LEFT:
                return new StringType(status.lowBeamLeft);
            case LOW_BEAM_RIGHT:
                return new StringType(status.lowBeamRight);
            case POSITION_LIGHTS:
                return new StringType(status.positionAny);
            case TURN_RIGHT:
                return new StringType(status.rightTurnAny);
            case STOP_LIGHTS:
                return new StringType(status.stopAny);
        }
        return UnDefType.UNDEF;
    }

    private State getSafetyValue(String channelId, Vrs status) {
        switch (channelId) {
            case AIRBAG_UPDATED:
                return new DateTimeType(status.airbagStatus.updatedAt);
            case AIRBAG_STATUS:
                return new StringType(status.airbagStatus.srsStatus);
            case SEATBELT_UPDATED:
                return new DateTimeType(status.seatBeltStatus.updatedAt);
            case SEATBELT_DRIVER:
                return OnOffType.from(status.seatBeltStatus.driver.fastened);
            case SEATBELT_PASSENGER:
                return OnOffType.from(status.seatBeltStatus.passenger.fastened);
            case SEATBELT_REAR_LEFT:
                return OnOffType.from(status.seatBeltStatus.driverRear.fastened);
            case SEATBELT_REAR_MIDDLE:
                return OnOffType.from(status.seatBeltStatus.midRear.fastened);
            case SEATBELT_REAR_RIGHT:
                return OnOffType.from(status.seatBeltStatus.passengerRear.fastened);
        }
        return UnDefType.UNDEF;
    }

    private State getTyreValue(String channelId, VehicleTyresStatus status) {
        switch (channelId) {
            case TYRE_UPDATED:
                return new DateTimeType(status.updatedAt);
            case TYRE_FRONT_LEFT:
                return new StringType(status.driverFrontTyre.pressure);
            case TYRE_FRONT_RIGHT:
                return new StringType(status.passengerFrontTyre.pressure);
            case TYRE_REAR_LEFT:
                return new StringType(status.driverRearTyre.pressure);
            case TYRE_REAR_RIGHT:
                return new StringType(status.passengerRearTyre.pressure);
        }
        return UnDefType.UNDEF;
    }

    private State getMaintenanceValue(String channelId, VehicleStateServiceMaintenance status) {
        switch (channelId) {
            case BRAKE_FLUID:
                return new StringType(status.brakeFluidLevelStatus);
            case COOLANT:
                return new StringType(status.coolantLevelStatus);
            case ENGINE_OIL_LEVEL:
                return new StringType(status.engineOilLevelStatus);
            case ENGINE_OIL_PRESSURE:
                return new StringType(status.engineOilPressureStatus);
            case SERVICE_WARNING:
                return new StringType(status.serviceWarningStatus);
            case WASHER_FLUID:
                return new StringType(status.washerFluidLevelStatus);
        }
        return UnDefType.UNDEF;
    }

    private State getTripValue(String channelId, Trip trip) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(trip.vehicleUpdatedAt);
            case CHANNEL_AVG_SPEED:
                return new QuantityType<>(trip.avgSpeed, KILOMETRE_PER_HOUR);
            case CHANNEL_LAST_TRIP_SPEED:
                return new QuantityType<>(trip.avgSpeedLastDrivingCycle, KILOMETRE_PER_HOUR);
            case CHANNEL_TRIP_METER:
                return new QuantityType<>(trip.tripMeter, KILO(METRE));
            case CHANNEL_TRIP_METER_2:
                return new QuantityType<>(trip.tripMeter2, KILO(METRE));
        }
        return UnDefType.UNDEF;
    }

    private State getVehicleStatusValue(String channelId, Bvs bvs, boolean driving) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(bvs.engineStatusUpdatedAt);
            case CHANNEL_ENGINE_STATUS:
                return new StringType(bvs.engineStatus);
            case CHANNEL_KEY_STATUS:
                return new StringType(bvs.keyStatus);
            case CHANNEL_USAGE_MODE:
                return new StringType(bvs.usageMode);
            case CHANNEL_DRIVING:
                return OnOffType.from(driving);
        }
        return UnDefType.UNDEF;
    }

    private State getEngineStatusValue(String channelId, Bvs bvs) {
        switch (channelId) {
            case CHANNEL_ENGINE_START:
                return "ENGINE_OFF".equalsIgnoreCase(bvs.engineStatus) ? OnOffType.OFF : OnOffType.ON;
        }
        return UnDefType.UNDEF;
    }

    private State getSpeedValue(String channelId, Speed speed) {
        switch (channelId) {
            case CHANNEL_TIMESTAMP:
                return new DateTimeType(speed.vehicleUpdatedAt);
            case CHANNEL_SPEED:
                return new QuantityType<>(speed.speed, KILOMETRE_PER_HOUR);
            case CHANNEL_DIRECTION:
                return new QuantityType<>(speed.direction, Units.DEGREE_ANGLE);
        }
        return UnDefType.UNDEF;
    }

    private Map<String, String> refreshProperties() {
        Map<String, String> properties = new HashMap<>();
        Bridge bridge = getBridge();
        if (bridge != null) {
            LynkcoBridgeHandler bridgeHandler = (LynkcoBridgeHandler) bridge.getHandler();
            if (bridgeHandler != null) {
                LynkcoDTO dto = bridgeHandler.getLynkcoThings().get(config.vin);
                if (dto != null) {
                    // properties.put(Thing.v, dto.getApplianceInfo().getBrand());
                }

            }
        }
        return properties;
    }
}
