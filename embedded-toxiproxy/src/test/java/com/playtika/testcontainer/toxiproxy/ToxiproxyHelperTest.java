package com.playtika.testcontainer.toxiproxy;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.NetworkSettings;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.ToxiproxyContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToxiproxyHelperTest {

    @Test
    void prefersExplicitAliasOverGeneratedTestcontainersAlias() {
        GenericContainer<?> container = mock(GenericContainer.class);
        when(container.getNetworkAliases())
                .thenReturn(Arrays.asList(null, "  ", "tc-aM5u9Wsq", "minio.testcontainer.docker"));

        assertThat(ToxiproxyHelper.getUpstreamAddress(container, 9000))
                .isEqualTo("minio.testcontainer.docker:9000");
    }

    @Test
    void preservesCustomAliasStartingWithTcPrefix() {
        GenericContainer<?> container = mock(GenericContainer.class);
        when(container.getNetworkAliases()).thenReturn(List.of("tc-aM5u9Wsq", "tc-my-service"));

        assertThat(ToxiproxyHelper.getUpstreamAddress(container, 8080))
                .isEqualTo("tc-my-service:8080");
    }

    @ParameterizedTest
    @ValueSource(strings = {"tc-aM5u9Wsq", "tc-12345678", "tc-ABCDEFGH"})
    void recognizesGeneratedBase58Aliases(String alias) {
        assertThat(ToxiproxyHelper.isGeneratedAlias(alias)).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "minio.testcontainer.docker",
            "tc-my-service",
            "tc-1234567",
            "tc-123456789",
            "tc-01234567",
            "tc-O1234567",
            "tc-I1234567",
            "tc-l1234567"
    })
    void doesNotMisclassifyNonGeneratedAliases(String alias) {
        assertThat(ToxiproxyHelper.isGeneratedAlias(alias)).isFalse();
    }

    @Test
    void prefersSharedNetworkAliasForMultiNetworkContainer() {
        GenericContainer<?> target = mock(GenericContainer.class);
        when(target.getNetworkAliases()).thenReturn(List.of("tc-NewRun12"));

        ContainerNetwork unrelatedNetwork = mockNetwork("net-other", List.of("other-only-alias"), "172.19.0.2");
        ContainerNetwork sharedNetwork = mockNetwork("net-shared", List.of("tc-OldRun99", "deadbeef1234"), "172.18.0.5");

        Map<String, ContainerNetwork> targetNetworks = new LinkedHashMap<>();
        targetNetworks.put("other", unrelatedNetwork);
        targetNetworks.put("shared", sharedNetwork);
        mockContainerNetworks(target, targetNetworks);

        ToxiproxyContainer toxiproxy = mock(ToxiproxyContainer.class);
        mockContainerNetworks(toxiproxy, Map.of("shared", mockNetwork("net-shared", List.of("toxiproxy"), "172.18.0.2")));

        assertThat(ToxiproxyHelper.getUpstreamAddress(target, toxiproxy, 9000))
                .isEqualTo("tc-OldRun99:9000");
    }

    @Test
    void prefersSharedNetworkIpWhenNoAliasesExistOnMultiNetworkContainer() {
        GenericContainer<?> target = mock(GenericContainer.class);
        when(target.getNetworkAliases()).thenReturn(List.of());

        ContainerNetwork bridgeNetwork = mockNetwork("net-bridge", null, "172.17.0.5");
        ContainerNetwork sharedNetwork = mockNetwork("net-shared", null, "172.18.0.7");

        Map<String, ContainerNetwork> targetNetworks = new LinkedHashMap<>();
        targetNetworks.put("bridge", bridgeNetwork);
        targetNetworks.put("shared", sharedNetwork);
        mockContainerNetworks(target, targetNetworks);

        ToxiproxyContainer toxiproxy = mock(ToxiproxyContainer.class);
        mockContainerNetworks(toxiproxy, Map.of("shared", mockNetwork("net-shared", null, "172.18.0.2")));

        assertThat(ToxiproxyHelper.getUpstreamAddress(target, toxiproxy, 5432))
                .isEqualTo("172.18.0.7:5432");
    }

    @Test
    void fallsBackToGeneratedAliasWhenContainerNotYetStarted() {
        GenericContainer<?> container = mock(GenericContainer.class);
        when(container.getNetworkAliases()).thenReturn(List.of("tc-aM5u9Wsq"));
        when(container.getContainerInfo()).thenReturn(null);
        when(container.isShouldBeReused()).thenReturn(true);

        assertThat(ToxiproxyHelper.getUpstreamAddress(container, 9000))
                .isEqualTo("tc-aM5u9Wsq:9000");
    }

    @Test
    void throwsWhenNoAliasOrNetworkInfoAvailable() {
        GenericContainer<?> container = mock(GenericContainer.class);
        when(container.getNetworkAliases()).thenReturn(null);
        when(container.getContainerInfo()).thenReturn(null);
        when(container.getDockerImageName()).thenReturn("minio/minio:latest");

        assertThatThrownBy(() -> ToxiproxyHelper.getUpstreamAddress(container, 9000))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("minio/minio:latest");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 65536})
    void rejectsInvalidPort(int invalidPort) {
        GenericContainer<?> container = mock(GenericContainer.class);

        assertThatThrownBy(() -> ToxiproxyHelper.getUpstreamAddress(container, invalidPort))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid target port");
    }

    @Test
    void createProxyUsesExplicitNetworkAliasAsUpstream() throws Exception {
        ToxiproxyClient toxiproxyClient = mock(ToxiproxyClient.class);
        ToxiproxyContainer toxiproxyContainer = mock(ToxiproxyContainer.class);
        GenericContainer<?> targetContainer = mock(GenericContainer.class);
        Proxy proxy = mock(Proxy.class);

        when(targetContainer.getNetworkAliases()).thenReturn(List.of("tc-aM5u9Wsq", "minio.testcontainer.docker"));
        when(toxiproxyClient.createProxy(eq("minio"), eq("0.0.0.0:8666"), eq("minio.testcontainer.docker:9000")))
                .thenReturn(proxy);
        when(toxiproxyContainer.getHost()).thenReturn("localhost");
        when(toxiproxyContainer.getMappedPort(8666)).thenReturn(32768);

        ToxiproxyClientProxy result = ToxiproxyHelper.createProxy(
                toxiproxyClient, toxiproxyContainer, targetContainer, 9000, "minio");

        verify(toxiproxyClient).createProxy("minio", "0.0.0.0:8666", "minio.testcontainer.docker:9000");
        assertThat(result.getContainerIpAddress()).isEqualTo("localhost");
        assertThat(result.getProxyPort()).isEqualTo(32768);
    }

    @Test
    void createProxyReusesExistingProxyOnReusedToxiproxyContainer() throws Exception {
        ToxiproxyClient toxiproxyClient = mock(ToxiproxyClient.class);
        ToxiproxyContainer toxiproxyContainer = mock(ToxiproxyContainer.class);
        GenericContainer<?> targetContainer = mock(GenericContainer.class);
        Proxy existingProxy = mock(Proxy.class);

        when(targetContainer.getNetworkAliases()).thenReturn(List.of("tc-NewRun12", "minio.testcontainer.docker"));
        when(toxiproxyClient.getProxyOrNull("minio")).thenReturn(existingProxy);
        when(existingProxy.getListen()).thenReturn("[::]:8666");
        when(existingProxy.getUpstream()).thenReturn("minio.testcontainer.docker:9000");
        when(existingProxy.isEnabled()).thenReturn(false);
        when(toxiproxyContainer.getHost()).thenReturn("localhost");
        when(toxiproxyContainer.getMappedPort(8666)).thenReturn(32768);

        ToxiproxyClientProxy result = ToxiproxyHelper.createProxy(
                toxiproxyClient, toxiproxyContainer, targetContainer, 9000, "minio");

        verify(existingProxy).enable();
        verify(existingProxy, never()).setUpstream(anyString());
        verify(toxiproxyClient, never()).createProxy(anyString(), anyString(), anyString());
        assertThat(result.getProxyPort()).isEqualTo(32768);
    }

    @Test
    void createProxyUpdatesUpstreamOnReusedProxyWhenTargetChanged() throws Exception {
        ToxiproxyClient toxiproxyClient = mock(ToxiproxyClient.class);
        ToxiproxyContainer toxiproxyContainer = mock(ToxiproxyContainer.class);
        Proxy existingProxy = mock(Proxy.class);

        when(toxiproxyClient.getProxyOrNull("minio")).thenReturn(existingProxy);
        when(existingProxy.getListen()).thenReturn("0.0.0.0:8667");
        when(existingProxy.getUpstream()).thenReturn("tc-StaleOld:9000");
        when(existingProxy.isEnabled()).thenReturn(true);
        when(toxiproxyContainer.getHost()).thenReturn("localhost");
        when(toxiproxyContainer.getMappedPort(8667)).thenReturn(32769);

        ToxiproxyClientProxy result = ToxiproxyHelper.createProxy(
                toxiproxyClient, toxiproxyContainer, "minio.testcontainer.docker", 9000, "minio");

        verify(existingProxy).setUpstream("minio.testcontainer.docker:9000");
        verify(toxiproxyClient, never()).createProxy(anyString(), anyString(), anyString());
        assertThat(result.getProxyPort()).isEqualTo(32769);
    }

    @Test
    void createProxySkipsPortsAlreadyBoundOnReusedToxiproxyContainer() throws Exception {
        ToxiproxyClient toxiproxyClient = mock(ToxiproxyClient.class);
        ToxiproxyContainer toxiproxyContainer = mock(ToxiproxyContainer.class);
        Proxy otherExisting = mock(Proxy.class);
        Proxy createdProxy = mock(Proxy.class);

        when(otherExisting.getListen()).thenReturn("0.0.0.0:8666");
        when(toxiproxyClient.getProxies()).thenReturn(List.of(otherExisting));
        when(toxiproxyClient.createProxy("redis", "0.0.0.0:8667", "redis.testcontainer.docker:6379"))
                .thenReturn(createdProxy);
        when(toxiproxyContainer.getHost()).thenReturn("localhost");
        when(toxiproxyContainer.getMappedPort(8667)).thenReturn(32770);

        ToxiproxyClientProxy result = ToxiproxyHelper.createProxy(
                toxiproxyClient, toxiproxyContainer, "redis.testcontainer.docker", 6379, "redis");

        verify(toxiproxyClient).createProxy("redis", "0.0.0.0:8667", "redis.testcontainer.docker:6379");
        assertThat(result.getProxyPort()).isEqualTo(32770);
    }

    @Test
    void isolatesPortAllocationPerToxiproxyContainerAndEnforcesExposedPortLimit() throws Exception {
        ToxiproxyClient client = mock(ToxiproxyClient.class);
        ToxiproxyContainer container1 = mock(ToxiproxyContainer.class);
        ToxiproxyContainer container2 = mock(ToxiproxyContainer.class);
        Proxy proxy = mock(Proxy.class);

        when(client.createProxy(anyString(), anyString(), anyString())).thenReturn(proxy);
        when(container1.getHost()).thenReturn("localhost");
        when(container1.getMappedPort(anyInt())).thenAnswer(inv -> inv.getArgument(0));
        when(container2.getHost()).thenReturn("localhost");
        when(container2.getMappedPort(anyInt())).thenAnswer(inv -> inv.getArgument(0));

        int maxProxies = ToxiproxyHelper.LAST_PROXIED_PORT - ToxiproxyHelper.FIRST_PROXIED_PORT + 1;
        for (int i = 0; i < maxProxies; i++) {
            ToxiproxyHelper.createProxy(client, container1, "svc-" + i, 8080, "proxy-" + i);
        }

        assertThatThrownBy(() -> ToxiproxyHelper.createProxy(client, container1, "overflow", 8080, "overflow"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Maximum number of proxies exceeded");

        // Second ToxiproxyContainer starts fresh at FIRST_PROXIED_PORT (8666)
        ToxiproxyHelper.createProxy(client, container2, "svc-fresh", 8080, "proxy-fresh");
        verify(client).createProxy("proxy-fresh", "0.0.0.0:8666", "svc-fresh:8080");
    }

    @Test
    void wrapsIOExceptionInUncheckedIOException() throws Exception {
        ToxiproxyClient client = mock(ToxiproxyClient.class);
        ToxiproxyContainer container = mock(ToxiproxyContainer.class);
        when(client.createProxy(anyString(), anyString(), anyString())).thenThrow(new IOException("connection refused"));

        assertThatThrownBy(() -> ToxiproxyHelper.createProxy(client, container, "minio.testcontainer.docker", 9000, "minio"))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("Failed to create toxiproxy for minio");
    }

    private static ContainerNetwork mockNetwork(String networkId, List<String> aliases, String ip) {
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getNetworkID()).thenReturn(networkId);
        when(network.getAliases()).thenReturn(aliases);
        when(network.getIpAddress()).thenReturn(ip);
        return network;
    }

    private static void mockContainerNetworks(GenericContainer<?> container, Map<String, ContainerNetwork> networks) {
        NetworkSettings settings = mock(NetworkSettings.class);
        when(settings.getNetworks()).thenReturn(networks);
        InspectContainerResponse info = mock(InspectContainerResponse.class);
        when(info.getNetworkSettings()).thenReturn(settings);
        when(container.getContainerInfo()).thenReturn(info);
    }
}
