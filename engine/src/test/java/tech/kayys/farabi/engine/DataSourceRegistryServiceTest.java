package tech.kayys.farabi.engine;

import static org.junit.jupiter.api.Assertions.*;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import tech.kayys.farabi.engine.DataSourceContracts.*;
import tech.kayys.farabi.engine.DataSourcePorts.*;

class DataSourceRegistryServiceTest {
    private ConnectionDefinition definition() {
        return new ConnectionDefinition("sales", "workspace-a", "Sales", ProviderKind.JDBC,
                "jdbc-test", URI.create("jdbc:postgresql://localhost:5432/db"), null, null, Map.of(),
                null, true, Instant.EPOCH);
    }

    @Test
    void authorizesBeforeRegisteringAndRejectsUnknownProvider() {
        var registry = new InMemoryRegistry();
        var service = new DataSourceRegistryService(registry, key -> Optional.empty(),
                (w, s, id, action) -> assertEquals(Action.REGISTER, action));
        assertThrows(IllegalArgumentException.class, () -> service.register(definition(), "alice"));
        assertTrue(registry.sources.isEmpty());
    }

    @Test
    void authorizesDiscoveryBeforeLookingUpWorkspaceScopedSource() {
        var registry = new InMemoryRegistry();
        registry.register(definition());
        var calls = new ArrayList<Action>();
        var service = new DataSourceRegistryService(registry, key -> Optional.empty(),
                (w, s, id, action) -> calls.add(action));
        assertThrows(IllegalArgumentException.class,
                () -> service.testConnection("sales", "workspace-b", "alice"));
        assertEquals(List.of(Action.TEST), calls);
    }


    @Test
    void delegatesDiscoveryToProviderOnlyAfterWorkspaceAuthorization() {
        var registry = new InMemoryRegistry();
        registry.register(definition());
        var provider = new Provider() {
            @Override public String providerKey() { return "jdbc-test"; }
            @Override public Capabilities capabilities(ConnectionDefinition d) {
                return new Capabilities(Set.of(Feature.SCHEMAS), 1, 1);
            }
            @Override public SourceHealth testConnection(ConnectionDefinition d) {
                return new SourceHealth(Health.AVAILABLE, Instant.EPOCH, null);
            }
            @Override public List<String> catalogs(ConnectionDefinition d) {
                return List.of("warehouse");
            }
            @Override public List<String> schemas(ConnectionDefinition d, String catalog) {
                return List.of("public");
            }
            @Override public List<CatalogEntry> datasets(
                    ConnectionDefinition d, String catalog, String schema) {
                return List.of(new CatalogEntry("warehouse.public.orders", "orders", EntryKind.TABLE));
            }
            @Override public List<ColumnMetadata> columns(
                    ConnectionDefinition d, String catalog, String schema, String dataset) {
                return List.of(new ColumnMetadata("id", LogicalType.INTEGER, false));
            }
        };
        var actions = new ArrayList<Action>();
        var service = new DataSourceRegistryService(registry,
                key -> "jdbc-test".equals(key) ? Optional.of(provider) : Optional.empty(),
                (w, subject, id, action) -> {
                    assertEquals("workspace-a", w);
                    assertEquals("alice", subject);
                    actions.add(action);
                });

        assertEquals(Health.AVAILABLE,
                service.testConnection("sales", "workspace-a", "alice").health());
        assertEquals(List.of("warehouse"), service.catalogs("sales", "workspace-a", "alice"));
        assertEquals(1, service.datasets("sales", "workspace-a", "warehouse", "public", "alice").size());
        assertEquals("id", service.columns(
                "sales", "workspace-a", "warehouse", "public", "orders", "alice").getFirst().name());
        assertEquals(List.of(Action.TEST, Action.DISCOVER, Action.DISCOVER, Action.DISCOVER), actions);
    }

    @Test
    void authorizesWorkspaceListAndReturnsOnlyThatWorkspace() {
        var registry = new InMemoryRegistry();
        registry.register(definition());
        registry.register(new ConnectionDefinition("other", "workspace-b", "Other", ProviderKind.JDBC,
                "jdbc-test", URI.create("jdbc:postgresql://localhost:5432/db"), null, null,
                Map.of(), null, true, Instant.EPOCH));
        var calls = new ArrayList<Action>();
        var service = new DataSourceRegistryService(registry, key -> Optional.empty(),
                (workspace, subject, source, action) -> {
                    assertEquals("workspace-a", workspace);
                    assertEquals("workspace-a", source);
                    calls.add(action);
                });

        assertEquals(List.of("sales"), service.list("workspace-a", "alice").stream()
                .map(ConnectionDefinition::sourceId).toList());
        assertEquals(List.of(Action.LIST), calls);
    }

    @Test
    void updateAndDeleteAreAuthorizedBeforeWorkspaceScopedMutation() {
        var registry = new InMemoryRegistry();
        registry.register(definition());
        var calls = new ArrayList<Action>();
        var service = new DataSourceRegistryService(registry,
                key -> "jdbc-test".equals(key) ? Optional.of(new Provider() {
                    @Override public String providerKey() { return "jdbc-test"; }
                    @Override public Capabilities capabilities(ConnectionDefinition d) {
                        return new Capabilities(Set.of(Feature.SCHEMAS), 1, 1);
                    }
                    @Override public SourceHealth testConnection(ConnectionDefinition d) {
                        return new SourceHealth(Health.UNKNOWN, Instant.EPOCH, null);
                    }
                    @Override public List<String> catalogs(ConnectionDefinition d) { return List.of(); }
                    @Override public List<String> schemas(ConnectionDefinition d, String c) { return List.of(); }
                    @Override public List<CatalogEntry> datasets(ConnectionDefinition d, String c, String sc) { return List.of(); }
                    @Override public List<ColumnMetadata> columns(ConnectionDefinition d, String c, String sc, String ds) { return List.of(); }
                }) : Optional.empty(),
                (workspace, subject, source, action) -> calls.add(action));

        ConnectionDefinition replacement = new ConnectionDefinition("sales", "workspace-a", "Sales Updated",
                ProviderKind.JDBC, "jdbc-test", URI.create("jdbc:postgresql://localhost:5432/newdb"),
                null, null, Map.of("applicationName", "farabi"), null, true, Instant.parse("2026-01-01T00:00:00Z"));
        service.update(replacement, "alice");
        assertEquals("Sales Updated", registry.find("sales", "workspace-a").orElseThrow().displayName());
        service.remove("sales", "workspace-a", "alice");
        assertTrue(registry.find("sales", "workspace-a").isEmpty());
        assertEquals(List.of(Action.UPDATE, Action.DELETE), calls);
    }

    private static final class InMemoryRegistry implements ConnectionRegistry {
        private final Map<String, ConnectionDefinition> sources = new HashMap<>();
        @Override public boolean register(ConnectionDefinition d) {
            return sources.putIfAbsent(d.workspaceId() + "/" + d.sourceId(), d) == null;
        }
        @Override public boolean replace(ConnectionDefinition d) {
            String key = d.workspaceId() + "/" + d.sourceId();
            if (!sources.containsKey(key)) return false;
            sources.put(key, d);
            return true;
        }
        @Override public Optional<ConnectionDefinition> find(String id, String workspace) {
            return Optional.ofNullable(sources.get(workspace + "/" + id));
        }
        @Override public List<ConnectionDefinition> list(String workspace) {
            return sources.values().stream().filter(d -> d.workspaceId().equals(workspace)).toList();
        }
        @Override public boolean remove(String id, String workspace) {
            return sources.remove(workspace + "/" + id) != null;
        }
    }
}
