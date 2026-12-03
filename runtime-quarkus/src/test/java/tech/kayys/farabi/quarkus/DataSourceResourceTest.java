package tech.kayys.farabi.quarkus;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.quarkus.security.identity.SecurityIdentity;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.kayys.farabi.engine.DataSourceContracts.ConnectionDefinition;
import tech.kayys.farabi.engine.DataSourceContracts.ProviderKind;
import tech.kayys.farabi.engine.DataSourceContracts.SecretReference;
import tech.kayys.farabi.engine.DataSourceRegistryService;

class DataSourceResourceTest {
    private SecurityIdentity identity;
    private DataSourceRegistryService service;
    private DataSourceResource resource;

    @BeforeEach
    void setUp() {
        identity = mock(SecurityIdentity.class);
        service = mock(DataSourceRegistryService.class);
        resource = new DataSourceResource();
        resource.identity = identity;
        resource.sources = service;
        when(identity.getAttribute("workspace_id")).thenReturn("workspace-a");
        when(identity.getPrincipal()).thenReturn(() -> "alice");
    }

    @Test
    void createUsesAuthenticatedWorkspaceAndReturnsNoSecretOrProperties() {
        var response = resource.create(new DataSourceResource.UpsertRequest(
                "warehouse", "Warehouse", ProviderKind.JDBC, "jdbc",
                "jdbc:postgresql://db.example.test:5432/warehouse", "warehouse", "public",
                Map.of("applicationName", "farabi"), "vault://workspace/warehouse", true));

        assertEquals(201, response.getStatus());
        var view = (DataSourceResource.DataSourceView) response.getEntity();
        assertEquals("warehouse", view.sourceId());
        assertFalse(response.getEntity().toString().contains("vault://"));
        verify(service).register(argThat(d -> d.workspaceId().equals("workspace-a")
                && d.credential().equals(new SecretReference("vault://workspace/warehouse"))), eq("alice"));
    }

    @Test
    void listAndGetUseOnlyAuthenticatedWorkspace() {
        var definition = definition();
        when(service.list("workspace-a", "alice")).thenReturn(java.util.List.of(definition));
        when(service.get("warehouse", "workspace-a", "alice")).thenReturn(definition);

        assertEquals(1, resource.list().size());
        assertEquals("warehouse", resource.get("warehouse").sourceId());
        verify(service).list("workspace-a", "alice");
        verify(service).get("warehouse", "workspace-a", "alice");
    }

    @Test
    void rejectsCredentialMaterialInGenericProperties() {
        assertThrows(jakarta.ws.rs.BadRequestException.class, () -> resource.create(
                new DataSourceResource.UpsertRequest("warehouse", "Warehouse", ProviderKind.JDBC, "jdbc",
                        "jdbc:postgresql://db.example.test:5432/warehouse", null, null,
                        Map.of("password", "plaintext-password"), null, true)));
        verifyNoInteractions(service);
    }

    @Test
    void updateCannotChangeWorkspaceOrSourceIdentityFromRequestBody() {
        when(service.get("warehouse", "workspace-a", "alice")).thenReturn(definition());
        var result = resource.update("warehouse", new DataSourceResource.UpsertRequest(
                "attacker-chosen-id", "Warehouse v2", ProviderKind.JDBC, "jdbc",
                "jdbc:postgresql://db2.example.test:5432/warehouse", null, null,
                Map.of(), null, true));

        assertEquals("warehouse", result.sourceId());
        verify(service).update(argThat(d -> d.sourceId().equals("warehouse")
                && d.workspaceId().equals("workspace-a")), eq("alice"));
    }

    @Test
    void missingWorkspaceClaimFailsClosed() {
        when(identity.getAttribute("workspace_id")).thenReturn(null);
        assertThrows(jakarta.ws.rs.ForbiddenException.class, resource::list);
        verifyNoInteractions(service);
    }

    private static ConnectionDefinition definition() {
        return new ConnectionDefinition("warehouse", "workspace-a", "Warehouse", ProviderKind.JDBC,
                "jdbc", URI.create("jdbc:postgresql://db.example.test:5432/warehouse"),
                "warehouse", "public", Map.of(), new SecretReference("vault://workspace/warehouse"),
                true, Instant.parse("2026-11-14T00:00:00Z"));
    }
}
