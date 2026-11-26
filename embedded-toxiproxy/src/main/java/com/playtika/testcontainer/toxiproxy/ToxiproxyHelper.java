package com.playtika.testcontainer.toxiproxy;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.ToxiproxyContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Helper class for creating and managing Toxiproxy proxies using ToxiproxyClient
 */
@Slf4j
@UtilityClass
public class ToxiproxyHelper {

    static final int FIRST_PROXIED_PORT = 8666;
    // Matches ToxiproxyContainer's exposed port range (32 ports: 8666..8697)
    static final int LAST_PROXIED_PORT = 8697;

    private static final Map<ToxiproxyContainer, AtomicInteger> NEXT_PORT_BY_CONTAINER =
            Collections.synchronizedMap(new WeakHashMap<>());

    // Matches GenericContainer's auto-generated ephemeral alias ("tc-" + Base58.randomString(8))
    private static final Pattern GENERATED_ALIAS_PATTERN = Pattern.compile("^tc-[1-9A-HJ-NP-Za-km-z]{8}$");

    /**
     * Creates (or reuses) a proxy for the given container using ToxiproxyClient.
     * This method replicates the behavior of ToxiproxyContainer.getProxy() including
     * sequential port allocation and port mapping.
     *
     * @param toxiproxyClient    The ToxiproxyClient instance
     * @param toxiproxyContainer The ToxiproxyContainer instance (for port mapping)
     * @param targetContainer    The target container to proxy
     * @param targetPort         The target port on the container
     * @param proxyName          The name for the proxy
     * @return ToxiproxyClientProxy wrapping the created or reused proxy
     */
    public static ToxiproxyClientProxy createProxy(ToxiproxyClient toxiproxyClient,
                                                    ToxiproxyContainer toxiproxyContainer,
                                                    GenericContainer<?> targetContainer,
                                                    int targetPort,
                                                    String proxyName) {
        String upstream = getUpstreamAddress(targetContainer, toxiproxyContainer, targetPort);
        return createProxyForUpstream(toxiproxyClient, toxiproxyContainer, upstream, proxyName);
    }

    /**
     * Creates (or reuses) a proxy for a target hostname using ToxiproxyClient.
     * This is useful when the target is identified by hostname rather than a container instance,
     * such as for Kafka which uses network aliases.
     *
     * @param toxiproxyClient    The ToxiproxyClient instance
     * @param toxiproxyContainer The ToxiproxyContainer instance (for port mapping)
     * @param targetHostname     The target hostname to proxy
     * @param targetPort         The target port
     * @param proxyName          The name for the proxy
     * @return ToxiproxyClientProxy wrapping the created or reused proxy
     */
    public static ToxiproxyClientProxy createProxy(ToxiproxyClient toxiproxyClient,
                                                    ToxiproxyContainer toxiproxyContainer,
                                                    String targetHostname,
                                                    int targetPort,
                                                    String proxyName) {
        Objects.requireNonNull(targetHostname, "targetHostname must not be null");
        validatePort(targetPort);
        String upstream = targetHostname + ":" + targetPort;
        return createProxyForUpstream(toxiproxyClient, toxiproxyContainer, upstream, proxyName);
    }

    private static ToxiproxyClientProxy createProxyForUpstream(ToxiproxyClient toxiproxyClient,
                                                                ToxiproxyContainer toxiproxyContainer,
                                                                String upstream,
                                                                String proxyName) {
        Objects.requireNonNull(toxiproxyClient, "toxiproxyClient must not be null");
        Objects.requireNonNull(toxiproxyContainer, "toxiproxyContainer must not be null");
        Objects.requireNonNull(proxyName, "proxyName must not be null");
        try {
            Proxy existingProxy = toxiproxyClient.getProxyOrNull(proxyName);
            if (existingProxy != null) {
                Integer existingPort = parseListenPort(existingProxy.getListen());
                if (existingPort != null
                        && existingPort >= FIRST_PROXIED_PORT
                        && existingPort <= LAST_PROXIED_PORT) {
                    if (!upstream.equals(existingProxy.getUpstream())) {
                        log.debug("Updating existing toxiproxy '{}' upstream from {} to {}",
                                proxyName, existingProxy.getUpstream(), upstream);
                        existingProxy.setUpstream(upstream);
                    }
                    if (!existingProxy.isEnabled()) {
                        existingProxy.enable();
                    }
                    int mappedPort = toxiproxyContainer.getMappedPort(existingPort);
                    log.debug("Reusing existing toxiproxy '{}' on port {} -> {}", proxyName, existingPort, upstream);
                    return new ToxiproxyClientProxy(existingProxy, toxiproxyContainer.getHost(), mappedPort);
                }
                existingProxy.delete();
            }

            int toxiPort = allocateNextPort(toxiproxyClient, toxiproxyContainer);
            Proxy proxy = toxiproxyClient.createProxy(proxyName, "0.0.0.0:" + toxiPort, upstream);
            int mappedPort = toxiproxyContainer.getMappedPort(toxiPort);
            log.debug("Created toxiproxy '{}' on port {} -> {}", proxyName, toxiPort, upstream);

            return new ToxiproxyClientProxy(proxy, toxiproxyContainer.getHost(), mappedPort);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create toxiproxy for " + proxyName, e);
        }
    }

    private static int allocateNextPort(ToxiproxyClient toxiproxyClient,
                                        ToxiproxyContainer toxiproxyContainer) throws IOException {
        Set<Integer> usedPorts = new HashSet<>();
        List<Proxy> existingProxies = toxiproxyClient.getProxies();
        if (existingProxies != null) {
            for (Proxy proxy : existingProxies) {
                if (proxy != null) {
                    Integer port = parseListenPort(proxy.getListen());
                    if (port != null) {
                        usedPorts.add(port);
                    }
                }
            }
        }

        AtomicInteger counter = NEXT_PORT_BY_CONTAINER.computeIfAbsent(
                toxiproxyContainer, ignored -> new AtomicInteger(FIRST_PROXIED_PORT));

        while (true) {
            int candidate = counter.getAndIncrement();
            if (candidate > LAST_PROXIED_PORT) {
                throw new IllegalStateException("Maximum number of proxies exceeded");
            }
            if (!usedPorts.contains(candidate)) {
                return candidate;
            }
        }
    }

    static Integer parseListenPort(String listen) {
        if (listen == null || listen.isBlank()) {
            return null;
        }
        int colonIdx = listen.lastIndexOf(':');
        if (colonIdx < 0 || colonIdx == listen.length() - 1) {
            return null;
        }
        try {
            return Integer.parseInt(listen.substring(colonIdx + 1));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * Gets the upstream address for a container.
     * Prefers an explicit (non-generated) network alias so container reuse works reliably
     * (Testcontainers prepends a new random {@code tc-<8chars>} alias at index 0 on every JVM run,
     * which does not exist on a reused container's Docker network).
     * If no explicit alias is configured, inspects the running container's actual Docker network
     * aliases/IP (prioritizing networks shared with {@code toxiproxyContainer}) before falling
     * back to any configured alias.
     */
    static String getUpstreamAddress(GenericContainer<?> container, int port) {
        return getUpstreamAddress(container, null, port);
    }

    static String getUpstreamAddress(GenericContainer<?> container,
                                     ToxiproxyContainer toxiproxyContainer,
                                     int port) {
        Objects.requireNonNull(container, "targetContainer must not be null");
        validatePort(port);

        List<String> networkAliases = container.getNetworkAliases();
        if (networkAliases != null && !networkAliases.isEmpty()) {
            String explicitAlias = networkAliases.stream()
                    .filter(alias -> alias != null && !alias.isBlank() && !isGeneratedAlias(alias))
                    .findFirst()
                    .orElse(null);
            if (explicitAlias != null) {
                log.debug("Resolved explicit upstream alias {}:{} for container {}",
                        explicitAlias, port, describeContainer(container));
                return explicitAlias + ":" + port;
            }
        }

        String liveAddress = getLiveContainerAddress(container, toxiproxyContainer);
        if (liveAddress != null) {
            log.debug("Resolved live container upstream {}:{} for container {}",
                    liveAddress, port, describeContainer(container));
            return liveAddress + ":" + port;
        }

        if (networkAliases != null) {
            String fallbackAlias = networkAliases.stream()
                    .filter(alias -> alias != null && !alias.isBlank())
                    .findFirst()
                    .orElse(null);
            if (fallbackAlias != null) {
                if (isGeneratedAlias(fallbackAlias) && container.isShouldBeReused()) {
                    log.warn("Container {} is configured for reuse without an explicit network alias and has not "
                                    + "started yet; falling back to generated alias '{}', which may not exist on a "
                                    + "reused Docker container. Configure an explicit network alias with "
                                    + "withNetworkAliases(...) to ensure reliable Toxiproxy routing.",
                            describeContainer(container), fallbackAlias);
                }
                return fallbackAlias + ":" + port;
            }
        }

        throw new IllegalStateException("Cannot determine upstream address for container "
                + describeContainer(container));
    }

    static boolean isGeneratedAlias(String alias) {
        return alias != null && GENERATED_ALIAS_PATTERN.matcher(alias).matches();
    }

    private static String getLiveContainerAddress(GenericContainer<?> container,
                                                  ToxiproxyContainer toxiproxyContainer) {
        InspectContainerResponse containerInfo = container.getContainerInfo();
        if (containerInfo == null || containerInfo.getNetworkSettings() == null) {
            return null;
        }
        Map<String, ContainerNetwork> networks = containerInfo.getNetworkSettings().getNetworks();
        if (networks == null || networks.isEmpty()) {
            return null;
        }

        Set<String> sharedNetworkIds = extractNetworkIds(toxiproxyContainer);
        if (!sharedNetworkIds.isEmpty()) {
            List<ContainerNetwork> sharedNetworks = new ArrayList<>();
            List<ContainerNetwork> otherNetworks = new ArrayList<>();
            for (ContainerNetwork network : networks.values()) {
                if (network == null) {
                    continue;
                }
                if (sharedNetworkIds.contains(network.getNetworkID())) {
                    sharedNetworks.add(network);
                } else {
                    otherNetworks.add(network);
                }
            }
            String addressOnSharedNetwork = findAddressInNetworks(sharedNetworks);
            if (addressOnSharedNetwork != null) {
                return addressOnSharedNetwork;
            }
            return findAddressInNetworks(otherNetworks);
        }

        return findAddressInNetworks(networks.values());
    }

    private static String findAddressInNetworks(Collection<ContainerNetwork> networks) {
        for (ContainerNetwork network : networks) {
            if (network != null && network.getAliases() != null) {
                for (String alias : network.getAliases()) {
                    if (alias != null && !alias.isBlank()) {
                        return alias;
                    }
                }
            }
        }
        for (ContainerNetwork network : networks) {
            if (network != null && network.getIpAddress() != null && !network.getIpAddress().isBlank()) {
                return network.getIpAddress();
            }
        }
        return null;
    }

    private static Set<String> extractNetworkIds(ToxiproxyContainer toxiproxyContainer) {
        if (toxiproxyContainer == null) {
            return Set.of();
        }
        Set<String> ids = new HashSet<>();
        InspectContainerResponse info = toxiproxyContainer.getContainerInfo();
        if (info != null && info.getNetworkSettings() != null && info.getNetworkSettings().getNetworks() != null) {
            for (ContainerNetwork network : info.getNetworkSettings().getNetworks().values()) {
                if (network != null && network.getNetworkID() != null && !network.getNetworkID().isBlank()) {
                    ids.add(network.getNetworkID());
                }
            }
        }
        if (ids.isEmpty()) {
            Network network = toxiproxyContainer.getNetwork();
            if (network != null && network.getId() != null && !network.getId().isBlank()) {
                ids.add(network.getId());
            }
        }
        return ids;
    }

    private static void validatePort(int port) {
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid target port: " + port);
        }
    }

    private static String describeContainer(GenericContainer<?> container) {
        String id = container.getContainerId();
        String image = container.getDockerImageName();
        if (id != null && !id.isBlank()) {
            return image != null ? image + " (" + id + ")" : id;
        }
        return image != null ? image : container.getClass().getSimpleName();
    }

    /**
     * Registers environment properties for a toxiproxy connection
     */
    public static void registerProxyEnvironment(ToxiproxyClientProxy proxy,
                                                 String propertyPrefix,
                                                 String propertySourceName,
                                                 ConfigurableEnvironment environment) {
        registerProxyEnvironment(proxy, propertyPrefix, propertySourceName, environment, "port");
    }

    /**
     * Registers environment properties for a toxiproxy connection with a custom port key.
     * This is useful for cases like Azurite which has multiple ports (blobStoragePort, queueStoragePort, etc.)
     */
    public static void registerProxyEnvironment(ToxiproxyClientProxy proxy,
                                                 String propertyPrefix,
                                                 String propertySourceName,
                                                 ConfigurableEnvironment environment,
                                                 String portKey) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(propertyPrefix + ".toxiproxy.host", proxy.getContainerIpAddress());
        map.put(propertyPrefix + ".toxiproxy." + portKey, proxy.getProxyPort());
        map.put(propertyPrefix + ".toxiproxy.proxyName", proxy.getName());

        MapPropertySource propertySource = new MapPropertySource(propertySourceName, map);
        environment.getPropertySources().addFirst(propertySource);
        log.info("Started {} ToxiProxy connection details {}", propertyPrefix, map);
    }
}
