package org.matsim.mpm.routing;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.matsim.api.core.v01.Id;
import org.matsim.api.core.v01.TransportMode;
import org.matsim.api.core.v01.network.Network;
import org.matsim.api.core.v01.population.Person;
import org.matsim.contrib.ev.fleet.ElectricVehicleSpecification;
import org.matsim.vehicles.Vehicle;
import org.matsim.api.core.v01.population.PopulationFactory;
import org.matsim.contrib.ev.EvConfigGroup;
import org.matsim.core.config.ConfigGroup;
import org.matsim.contrib.ev.discharging.AuxEnergyConsumption;
import org.matsim.contrib.ev.discharging.DriveEnergyConsumption;
import org.matsim.contrib.ev.fleet.ElectricFleetSpecification;
import org.matsim.contrib.ev.infrastructure.ChargingInfrastructureSpecification;
import org.matsim.mpm.stats.ChargerWaitingTimeTracker;
import org.matsim.mpm.stats.RouteDetourTracker;
import org.matsim.core.config.Config;
import org.matsim.core.config.groups.RoutingConfigGroup;
import org.matsim.core.config.groups.RoutingConfigGroup.AccessEgressType;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.network.algorithms.TransportModeNetworkFilter;
import org.matsim.core.router.DefaultRoutingModules;
import org.matsim.core.router.RoutingModule;
import org.matsim.core.router.SingleModeNetworksCache;
import org.matsim.core.router.costcalculators.TravelDisutilityFactory;
import org.matsim.core.router.util.LeastCostPathCalculator;
import org.matsim.core.router.util.LeastCostPathCalculatorFactory;
import org.matsim.core.router.util.TravelTime;
import org.matsim.mpm.LinkSpeedFactor;
import org.matsim.core.trafficmonitoring.FreeSpeedTravelTime;

import com.google.inject.Inject;
import com.google.inject.Provider;
import com.google.inject.name.Named;

import org.matsim.mpm.discharging.MpmDischargingModule;

public class MpmEvNetworkRoutingProvider implements Provider<RoutingModule> {
    private static final Logger log = LogManager.getLogger(MpmEvNetworkRoutingProvider.class);

    private final String routingMode;
    @Inject
    private Map<String, TravelTime> travelTimes;

    @Inject
    private Map<String, TravelDisutilityFactory> travelDisutilityFactories;

    @Inject
    private SingleModeNetworksCache singleModeNetworksCache;

    @Inject
    private Config config;

    @Inject
    private RoutingConfigGroup routingConfigGroup;

    @Inject
    private Network network;

    @Inject
    private PopulationFactory populationFactory;

    @Inject
    private LeastCostPathCalculatorFactory leastCostPathCalculatorFactory;

    @Inject
    private ElectricFleetSpecification electricFleetSpecification;

    @Inject
    private ChargingInfrastructureSpecification chargingInfrastructureSpecification;

    // Debug-freie Factory (C1): identische Physik wie die QSim-Factory, aber ohne
    // resistance_debug.csv — Router-Schaetzungen kontaminieren die CSV nicht mehr.
    @Inject
    @Named(MpmDischargingModule.ROUTING_FACTORY)
    private DriveEnergyConsumption.Factory driveConsumptionFactory;

    @Inject
    private AuxEnergyConsumption.Factory auxConsumptionFactory;

    @Inject
    private ChargerWaitingTimeTracker chargerWaitingTimeTracker;

    @Inject
    private RouteDetourTracker routeDetourTracker;

    /**
     * This is the older (and still more standard) constructor, where the routingMode and the resulting mode were the
     * same.
     *
     * @param mode
     */
    public MpmEvNetworkRoutingProvider(String mode) {
        this(mode, mode);
    }

    /**
     * The effect of this constructor is a router configured for "routingMode" will be used for routing, but the route
     * will then have the mode "mode".   So one can, for example, have an uncongested and a congested within-day router,
     * for travellers who first might be unaware, but then switch on some help, and the both produce a route of type "car".
     *
     * @param mode
     * @param routingMode
     */
    public MpmEvNetworkRoutingProvider(String mode, String routingMode) {
        this.mode = mode;
        this.routingMode = routingMode;
    }

    private final String mode;

    /** maximumVelocity des E-Fahrzeugs der Person; ohne E-Fahrzeug der bisherige Festwert. */
    private double maxVehicleSpeed(Person person) {
        if (person != null) {
            String suffix = mode.equals(TransportMode.car) ? "" : "_" + mode;
            ElectricVehicleSpecification ev = electricFleetSpecification.getVehicleSpecifications()
                    .get(Id.create(person.getId() + suffix, Vehicle.class));
            if (ev != null) {
                return MpmEvNetworkRoutingModule.maxVehicleSpeed(ev);
            }
        }
        return MpmEvNetworkRoutingModule.DEFAULT_MAX_VEHICLE_SPEED;
    }

    @Override
    public RoutingModule get() {
        log.debug("requesting network routing module with routingMode=" + routingMode + ";\tmode=" + mode);

        // the network refers to the (transport)mode:
        Network filteredNetwork;

        // Ensure this is not performed concurrently by multiple threads!
        synchronized (this.singleModeNetworksCache.getSingleModeNetworksCache()) {

            filteredNetwork = this.singleModeNetworksCache.getSingleModeNetworksCache().get(mode);
            if (filteredNetwork == null) {
                TransportModeNetworkFilter filter = new TransportModeNetworkFilter(network);
                Set<String> modes = new HashSet<>();
                modes.add(mode);
                filteredNetwork = NetworkUtils.createNetwork(config);
                filter.filter(filteredNetwork, modes);
                this.singleModeNetworksCache.getSingleModeNetworksCache().put(mode, filteredNetwork);
            }
        }

        // Use free-flow travel time capped at the vehicle's own maximumVelocity for deterministic routing.
        // This keeps planned leg travel times consistent with the QSim speed limit.
        TravelTime travelTime = (link, time, person, vehicle) ->
                link.getLength() / (Math.min(maxVehicleSpeed(person), link.getFreespeed(time))
                        * LinkSpeedFactor.of(link));

        TravelDisutilityFactory travelDisutilityFactory = this.travelDisutilityFactories.get(routingMode);
        if (travelDisutilityFactory == null) {
            throw new RuntimeException("No TravelDisutilityFactory bound for mode " + routingMode + ".");
        }

        LeastCostPathCalculator routeAlgo = leastCostPathCalculatorFactory.createPathCalculator(filteredNetwork,
                travelDisutilityFactory.createTravelDisutility(travelTime), travelTime);

        // Load rest areas from file if configured (optional — null restAreasFile preserves old behavior).
        List<RestAreaSpecification> restAreas = new ArrayList<>();
        MpmRoutingConfigGroup mpmCfg = (MpmRoutingConfigGroup) config.getModules().get(MpmRoutingConfigGroup.GROUP_NAME);
        if (mpmCfg != null && mpmCfg.restAreasFile != null) {
            new RestAreaReader(restAreas).parse(
                    ConfigGroup.getInputFileURL(config.getContext(), mpmCfg.restAreasFile));
        }

        // the following again refers to the (transport)mode, since it will determine the mode of the leg on the network:
        if (!routingConfigGroup.getAccessEgressType().equals(AccessEgressType.none)) {
            throw new IllegalArgumentException("Bushwacking is not currently supported by the EV routing module");
        } else {
            return new MpmEvNetworkRoutingModule(mode, filteredNetwork,
                    DefaultRoutingModules.createPureNetworkRouter(mode, populationFactory, filteredNetwork, routeAlgo),
                    electricFleetSpecification, chargingInfrastructureSpecification, travelTime,
                    driveConsumptionFactory, auxConsumptionFactory, EvConfigGroup.get(config),
                    chargerWaitingTimeTracker, restAreas,
                    routeDetourTracker);
        }
    }
}