package tech.kayys.farabi.quarkus;

import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tech.kayys.farabi.engine.DataSourceContracts.Capabilities;
import tech.kayys.farabi.engine.DataSourceContracts.CatalogEntry;
import tech.kayys.farabi.engine.DataSourceContracts.ColumnMetadata;
import tech.kayys.farabi.engine.DataSourceContracts.ConnectionDefinition;
import tech.kayys.farabi.engine.DataSourceContracts.ProviderKind;
import tech.kayys.farabi.engine.DataSourceContracts.SecretReference;
import tech.kayys.farabi.engine.DataSourceContracts.SourceHealth;
import tech.kayys.farabi.engine.DataSourceRegistryService;

/**
 * Authenticated workspace-scoped datasource management API.
 *
 * <p>Workspace and subject are always derived from the authenticated identity.
 * Credentials are accepted only as opaque secret references and are never
 * included in API responses.</p>
 */
@Path("/api/data-sources")
@Authenticated
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class DataSourceResource {
    @Inject SecurityIdentity identity;
    @Inject DataSourceRegistryService sources;

    @POST
    public Response create(UpsertRequest request) {
        ConnectionDefinition definition = definition(null, request, Instant.now());
        sources.register(definition, subject());
        return Response.created(URI.create("/api/data-sources/" + definition.sourceId()))
                .entity(view(definition)).build();
    }

    @GET
    public List<DataSourceView> list() {
        return sources.list(workspace(), subject()).stream().map(this::view).toList();
    }

    @GET
    @Path("/{sourceId}")
    public DataSourceView get(@PathParam("sourceId") String sourceId) {
        return view(sources.get(sourceId, workspace(), subject()));
    }

    @PUT
    @Path("/{sourceId}")
    public DataSourceView update(@PathParam("sourceId") String sourceId, UpsertRequest request) {
        ConnectionDefinition current = sources.get(sourceId, workspace(), subject());
        ConnectionDefinition replacement = definition(sourceId, request, current.createdAt());
        sources.update(replacement, subject());
        return view(replacement);
    }

    @DELETE
    @Path("/{sourceId}")
    public Response delete(@PathParam("sourceId") String sourceId) {
        sources.remove(sourceId, workspace(), subject());
        return Response.noContent().build();
    }

    @POST
    @Path("/{sourceId}/test")
    public SourceHealth test(@PathParam("sourceId") String sourceId) {
        return sources.testConnection(sourceId, workspace(), subject());
    }

    @GET
    @Path("/{sourceId}/capabilities")
    public Capabilities capabilities(@PathParam("sourceId") String sourceId) {
        return sources.capabilities(sourceId, workspace(), subject());
    }

    @GET
    @Path("/{sourceId}/catalogs")
    public List<String> catalogs(@PathParam("sourceId") String sourceId) {
        return sources.catalogs(sourceId, workspace(), subject());
    }

    @GET
    @Path("/{sourceId}/schemas")
    public List<String> schemas(@PathParam("sourceId") String sourceId,
                                @QueryParam("catalog") String catalog) {
        return sources.schemas(sourceId, workspace(), catalog, subject());
    }

    @GET
    @Path("/{sourceId}/datasets")
    public List<CatalogEntry> datasets(@PathParam("sourceId") String sourceId,
                                       @QueryParam("catalog") String catalog,
                                       @QueryParam("schema") String schema) {
        return sources.datasets(sourceId, workspace(), catalog, schema, subject());
    }

    @GET
    @Path("/{sourceId}/columns")
    public List<ColumnMetadata> columns(@PathParam("sourceId") String sourceId,
                                        @QueryParam("catalog") String catalog,
                                        @QueryParam("schema") String schema,
                                        @QueryParam("dataset") String dataset) {
        if (dataset == null || dataset.isBlank()) throw new BadRequestException("dataset query parameter is required");
        return sources.columns(sourceId, workspace(), catalog, schema, dataset, subject());
    }

    private ConnectionDefinition definition(String sourceId, UpsertRequest request, Instant createdAt) {
        Objects.requireNonNull(request, "request");
        String id = sourceId == null ? request.sourceId() : sourceId;
        if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,62}")) {
            throw new BadRequestException("sourceId must be 1-63 URL-safe characters");
        }
        if (request.providerKind() == null) throw new BadRequestException("providerKind is required");
        if (request.endpoint() == null || request.endpoint().isBlank()) throw new BadRequestException("endpoint is required");
        Map<String, String> properties = request.properties() == null ? Map.of() : Map.copyOf(request.properties());
        for (String key : properties.keySet()) {
            String normalized = key.toLowerCase(java.util.Locale.ROOT);
            if (normalized.contains("password") || normalized.contains("secret")
                    || normalized.contains("token") || normalized.contains("credential")
                    || normalized.contains("api-key") || normalized.contains("apikey")) {
                throw new BadRequestException("sensitive connection values must be stored in the secret manager");
            }
        }
        try {
            return new ConnectionDefinition(id, workspace(), request.displayName(),
                    request.providerKind(), request.providerKey(), URI.create(request.endpoint()),
                    request.catalog(), request.schema(), properties,
                    request.credentialReference() == null || request.credentialReference().isBlank()
                            ? null : new SecretReference(request.credentialReference()),
                    request.readOnly(), createdAt);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new BadRequestException("invalid datasource definition: " + invalid.getMessage(), invalid);
        }
    }

    private DataSourceView view(ConnectionDefinition definition) {
        return new DataSourceView(definition.sourceId(), definition.displayName(), definition.providerKind(),
                definition.providerKey(), definition.endpoint().toString(), definition.catalog(),
                definition.schema(), definition.readOnly(), definition.createdAt());
    }

    private String workspace() {
        Object value = identity.getAttribute("workspace_id");
        if (!(value instanceof String workspace) || workspace.isBlank()) {
            throw new ForbiddenException("authenticated identity is missing workspace scope");
        }
        return workspace;
    }

    private String subject() {
        String value = identity.getPrincipal() == null ? null : identity.getPrincipal().getName();
        if (value == null || value.isBlank()) throw new ForbiddenException("authenticated identity is missing subject");
        return value;
    }

    public record UpsertRequest(
            String sourceId,
            String displayName,
            ProviderKind providerKind,
            String providerKey,
            String endpoint,
            String catalog,
            String schema,
            Map<String, String> properties,
            String credentialReference,
            boolean readOnly) {}

    /** Deliberately excludes secret references and arbitrary connection properties. */
    public record DataSourceView(
            String sourceId,
            String displayName,
            ProviderKind providerKind,
            String providerKey,
            String endpoint,
            String catalog,
            String schema,
            boolean readOnly,
            Instant createdAt) {}
}
