package org.metadatacenter.cedar.group.resources;

import org.jspecify.annotations.Nullable;
import java.util.Locale;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.dropwizard.jersey.PATCH;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.NameLength;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.error.CedarAssertionResult;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.exception.CedarBackendException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.id.CedarGroupId;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.response.FolderServerGroupListResponse;
import org.metadatacenter.operation.CedarOperations;
import org.metadatacenter.rest.assertion.noun.CedarParameter;
import org.metadatacenter.rest.assertion.noun.CedarRequestBody;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.CallerGroup;
import org.metadatacenter.server.GroupServiceSession;
import org.metadatacenter.server.GroupAdministrationRefusedException;
import org.metadatacenter.server.GroupAdministrator;
import org.metadatacenter.server.GroupCallerMembership;
import org.metadatacenter.server.GroupDeparture;
import org.metadatacenter.server.ResourcePage;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.VersionedGroupUsers;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.server.neo4j.NodeLabel;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.neo4j.util.Neo4JUtil;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.search.permission.SearchPermissionEnqueueService;
import org.metadatacenter.server.security.model.auth.CedarGroupUsers;
import org.metadatacenter.server.security.model.auth.CedarGroupUsersRequest;
import org.metadatacenter.util.http.CedarUrlUtil;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.neo4j.driver.exceptions.ClientException;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.metadatacenter.util.http.PagedQuery;
import org.metadatacenter.util.http.PagedListResponse;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LIMIT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_OFFSET;
import java.util.Map;
import java.util.Objects;

import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.constant.HttpConstants.CONTENT_TYPE_APPLICATION_MERGE_PATCH_JSON;
import static org.metadatacenter.error.CedarErrorKey.*;
import static org.metadatacenter.rest.assertion.GenericAssertions.*;
import static org.metadatacenter.server.security.model.auth.CedarPermission.*;

@Path("/groups")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Groups")
@SecurityRequirement(name = "api_key")
public class GroupsResource extends AbstractGroupServerResource {

  private static final String UPDATE_REFUSED = "Only the administrators can update the group!";

  /**
   * What the pages call the built-in group of every user, in each language they are shown in. Another
   * group of one of these names could not be told from it, and sharing with one would seem to share
   * with the other.
   */
  private static final Set<String> BUILT_IN_GROUP_NAMES = Set.of("everybody", "everyone", "mindenki");
  private static final String DELETE_REFUSED = "Only the administrators can delete the group!";

  private static @Nullable SearchPermissionEnqueueService searchPermissionEnqueueService;

  public GroupsResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  public static void injectSearchPermissionService(SearchPermissionEnqueueService searchPermissionEnqueueService) {
    GroupsResource.searchPermissionEnqueueService = searchPermissionEnqueueService;
  }

  private static SearchPermissionEnqueueService searchPermissionEnqueueService() {
    return present(searchPermissionEnqueueService,
        "The group server's searchPermissionEnqueueService was not injected");
  }

  /** A value the code before this point guarantees, or a failure saying what was missing. */
  public static <T> T present(@Nullable T value, String failure) {
    if (value == null) {
      throw new IllegalStateException(failure);
    }
    return value;
  }

  @GET
  @Timed
  @Operation(summary = "List groups",
      description = "Return one page of groups, ordered by identifier. Groups are visible to anyone who may read "
          + "them; membership is not what decides whether a group is listed.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of groups",
          content = @Content(schema = @Schema(ref = "#/components/schemas/GroupList"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The limit or offset is out of range"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller lacks the group read permission"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findGroups(
      @Parameter(description = "Page size, from 1 to 500; defaults to 100",
          schema = @Schema(minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limit,
      @Parameter(description = "Rows to skip; defaults to 0",
          schema = @Schema(minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offset) throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(GROUP_READ);

    GroupServiceSession groupSession = dataServices.getGroupServiceSession(c);
    PagedQuery page = new PagedQuery(100, 500).limit(limit).offset(offset)
        .queryParameters(uriInfo.getQueryParameters());
    page.validate();
    ResourcePage<FolderServerGroup> groups = groupSession.findGroups(page.getLimit(), page.getOffset());
    FolderServerGroupListResponse rows = new FolderServerGroupListResponse();
    rows.setGroups(groups.resources());
    GroupPage result = new GroupPage(rows, uriInfo.getRequestUri().toString(), groups.totalCount(),
        page.getLimit(), page.getOffset());
    return Response.ok(result).build();
  }

  @POST
  @Timed
  @Operation(summary = "Create a group",
      description = "Create a group from a name and a description. Names are unique, so a name "
          + "already in use is refused rather than resolved.")
  @RequestBody(description = "The new group's name and description", required = true,
      content = @Content(mediaType = MediaType.APPLICATION_JSON,
          schema = @Schema(ref = "#/components/schemas/GroupWriteRequest")))
  @ApiResponses({
      @ApiResponse(responseCode = "201", description = "The group as created",
          content = @Content(schema = @Schema(ref = "#/components/schemas/Group")),
          headers = {
              @Header(name = "Location", description = "URL of the new group.", schema = @Schema(type = "string")),
              @Header(name = "ETag", description = "Strong validator for the group's current revision.", schema = @Schema(type = "string"))
          }),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The name or the description is missing"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller lacks the group create permission"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A group of that name already exists"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The request Content-Type is not application/json"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response createGroup() throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(GROUP_CREATE);

    CedarRequestBody requestBody = c.request().getRequestBody()
        .mustHaveOnly("schema:name", "schema:description");

    requestBody.mustHaveStringValues("schema:name", "schema:description");
    CedarParameter groupName = requestBody.get("schema:name");
    NameLength.check(groupName.stringValue());
    CedarParameter groupDescription = requestBody.get("schema:description");
    c.should(groupName, groupDescription).be(NonNull).otherwiseBadRequest();

    GroupServiceSession groupSession = dataServices.getGroupServiceSession(c);

    refuseBuiltInName(groupName.stringValue());
    FolderServerGroup oldGroup = groupSession.findGroupByName(groupName.stringValue());
    c.should(oldGroup).be(Null).otherwiseConflict(
        new CedarErrorPack()
            .message("There is a group with the same name present in the system. Group names must be unique!")
            .operation(CedarOperations.lookup(FolderServerGroup.class, "schema:name", groupName))
            .errorKey(CedarErrorKey.GROUP_ALREADY_PRESENT)
    );

    FolderServerGroup newGroup;
    try {
      newGroup = groupSession.createGroup(groupName.stringValue(), groupDescription.stringValue());
    } catch (RuntimeException e) {
      // Two creates of one name can both pass the lookup above. The graph's unique constraint on the
      // lowercased name refuses the second insert, and that caller is answered as the lookup would have.
      if (!isGroupNameConstraintViolation(e)) {
        throw e;
      }
      throw groupNameTaken(groupName.stringValue());
    }
    c.should(newGroup).be(NonNull).otherwiseInternalServerError(
        new CedarErrorPack()
            .message("There was an error while creating the group!")
            .operation(CedarOperations.create(FolderServerGroup.class, "schema:name", groupName))
    );

    UriBuilder builder = uriInfo.getAbsolutePathBuilder();
    URI uri = builder.path(CedarUrlUtil.urlEncode(newGroup.getId())).build();
    return Response.created(uri).header(HttpHeaders.ETAG, RevisionPreconditionParser.format(1L))
        .entity(newGroup).build();
  }

  @GET
  @Timed
  @Path("/{id}")
  @Operation(summary = "Get a group",
      description = "Return one group. The ETag it carries is what a later update or delete must "
          + "supply in If-Match.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The group",
          content = @Content(schema = @Schema(ref = "#/components/schemas/Group")),
          headers = @Header(name = "ETag", description = "Strong validator for the group's current revision.", schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", description = "Invalid group selector", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller lacks the group read permission"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such group"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findGroup(
      @Parameter(description = "Group UUID, groups/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.GROUP, id);
    c.must(c.user()).have(GROUP_READ);

    GroupServiceSession groupSession = dataServices.getGroupServiceSession(c);

    CedarGroupId gid = CedarGroupId.build(id);
    VersionedResource<FolderServerGroup> snapshot = groupSession.findVersionedGroupById(gid);
    c.should(snapshot).be(NonNull).otherwiseNotFound(
        new CedarErrorPack()
            .message("The group can not be found by id!")
            .errorKey(GROUP_NOT_FOUND)
            .operation(CedarOperations.lookup(FolderServerGroup.class, "id", id))
    );

    return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(snapshot.revision()))
        .entity(snapshot.resource()).build();
  }

  @PUT
  @Timed
  @Path("/{id}")
  @Operation(summary = "Rename a group",
      description = "Change a group's name or description. Only an administrator of the group may change it. The group-update permission every user holds does not gate this on its own. The built-in special groups "
          + "cannot be changed at all.",
      parameters = @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true,
          description = "The group's current ETag, as returned by GET. A write without it is refused with "
              + "428, and a stale one with 412, so a change can not silently overwrite one that "
              + "landed since the group was read.", schema = @Schema(type = "string")))
  @RequestBody(description = "The replacement name and description", required = true,
      content = @Content(mediaType = MediaType.APPLICATION_JSON,
          schema = @Schema(ref = "#/components/schemas/GroupWriteRequest")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The group as updated",
          content = @Content(schema = @Schema(ref = "#/components/schemas/Group")),
          headers = @Header(name = "ETag", description = "Strong validator for the group's current revision.", schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Nothing to change, or the group is a special group"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller does not administer this group"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such group"),
      @ApiResponse(responseCode = "412", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The If-Match value is stale, or the group has since been deleted"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The request Content-Type is not application/json"),
      @ApiResponse(responseCode = "428", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Updating a group requires its current ETag in If-Match"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response updateGroup(
      @Parameter(description = "Group UUID, groups/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.GROUP, id);
    c.must(c.user()).have(GROUP_UPDATE);

    CedarRequestBody requestBody = c.request().getRequestBody()
        .mustHaveOnly("schema:name", "schema:description");

    GroupServiceSession groupSession = dataServices.getGroupServiceSession(c);
    CedarGroupId gid = CedarGroupId.build(id);

    // Look the group up before asking for a precondition: a write to a group that does not exist was
    // told to send If-Match, as if there were something to send it for. A conditional write to one is
    // a write to a group that has since gone.
    String ifMatch = c.getIfMatchHeader();
    boolean conditional = !RevisionPreconditionParser.isAbsent(ifMatch);
    FolderServerGroup existingGroup = groupSession.findGroupById(gid);
    if (existingGroup == null) {
      if (conditional) {
        return groupUpdateTargetDeleted();
      }
      c.should(existingGroup).be(NonNull).otherwiseNotFound(
          new CedarErrorPack()
              .message("The group can not be found by id!")
              .errorKey(GROUP_NOT_FOUND)
              .operation(CedarOperations.lookup(FolderServerGroup.class, "id", id))
      );
    }
    String presentIfMatch = conditional ? ifMatch : null;
    if (presentIfMatch == null) {
      return CedarResponse.preconditionRequired()
          .message("Updating a group requires the ETag returned by GET in If-Match")
          .build();
    }
    RevisionPrecondition precondition = RevisionPreconditionParser.parse(presentIfMatch);
    requireNonSpecialGroup(existingGroup, gid);

    // Only an administrator of this group may rename it. GROUP_UPDATE is held by every user, so it
    // gates nothing on its own; without this check any user could rename any group. Mirrors the check
    // in updateGroupMembers and deleteGroup.
    boolean isAdministrator = groupSession.userAdministersGroup(gid) || c.requireCedarUser().has(UPDATE_NOT_ADMINISTERED_GROUP);
    if (!isAdministrator && groupSession.findGroupById(gid) == null) {
      return groupUpdateTargetDeleted();
    }
    c.should(isAdministrator).be(True).otherwiseForbidden(
        new CedarErrorPack()
            .errorKey(GROUP_CAN_BY_MODIFIED_ONLY_BY_GROUP_ADMIN)
            .message(UPDATE_REFUSED)
            .operation(CedarOperations.update(FolderServerGroup.class, "id", id))
    );

    requestBody.mustHaveStringValues("schema:name", "schema:description");
    CedarParameter groupName = requestBody.get("schema:name");
    NameLength.check(groupName.stringValue());
    CedarParameter groupDescription = requestBody.get("schema:description");
    c.should(groupName, groupDescription).be(NonNull).otherwiseBadRequest();

    // check if the new name is unique
    if (theyDiffer(existingGroup.getName(), groupName.stringValue())) {
      refuseBuiltInName(groupName.stringValue());
    }
    FolderServerGroup otherGroup = groupSession.findGroupByName(groupName.stringValue());
    checkUniqueness(otherGroup, existingGroup);

    String name = present(groupName.stringValue(), "The group name was asserted to be non-null, but has no value");
    Map<NodeProperty, String> updateFields = new HashMap<>();
    updateFields.put(NodeProperty.NAME, name);
    updateFields.put(NodeProperty.NAME_LOWER, name.toLowerCase(Locale.ROOT));
    updateFields.put(NodeProperty.DESCRIPTION, groupDescription.stringValue());
    VersionedResource<FolderServerGroup> updatedGroup;
    try {
      updatedGroup = groupSession.updateGroupById(gid, updateFields, precondition);
    } catch (GroupAdministrationRefusedException e) {
      return administrationRefused(id, GROUP_CAN_BY_MODIFIED_ONLY_BY_GROUP_ADMIN, UPDATE_REFUSED);
    } catch (RevisionConflictException e) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
          .message("The group has been updated since it was read")
          .build();
    } catch (RuntimeException e) {
      // As with a create, two renames to one name can both pass the lookup above, and the graph's
      // unique constraint refuses the second write.
      if (!isGroupNameConstraintViolation(e)) {
        throw e;
      }
      throw groupNameTaken(groupName.stringValue());
    }

    if (updatedGroup == null) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .message("The group was deleted before the update could be applied")
          .build();
    }

    return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(updatedGroup.revision()))
        .entity(updatedGroup.resource()).build();
  }

  private static void checkUniqueness(FolderServerGroup otherGroup, FolderServerGroup existingGroup) throws CedarException {
    if (otherGroup != null && !otherGroup.getId().equals(existingGroup.getId())) {
      // 409 and the same error key as createGroup, which rejects the identical condition: the request
      // is well formed and permitted, it collides with existing state. A 400 tells the client to fix a
      // request that has nothing wrong with it, and without the key the collision can only be
      // recognized by reading the message.
      CedarAssertionResult ar = new CedarAssertionResult(
          "There is a group with the new name present in the system. Group names must be unique!")
          .parameter("schema:name", otherGroup.getName())
          .parameter("id", otherGroup.getId())
          .errorKey(CedarErrorKey.GROUP_ALREADY_PRESENT)
          .conflict();
      throw new CedarBackendException(ar);
    }
  }

  /** Refuses a name the built-in group of every user is known by, as a name another group already has. */
  private static void refuseBuiltInName(@Nullable String name) throws CedarException {
    if (name != null && BUILT_IN_GROUP_NAMES.contains(name.strip().toLowerCase(Locale.ROOT))) {
      throw groupNameTaken(name);
    }
  }

  private static void requireNonSpecialGroup(FolderServerGroup existingGroup, CedarGroupId id)
      throws CedarException {
    if (existingGroup.getSpecialGroup() != null) {
      CedarAssertionResult ar = new CedarAssertionResult("Special groups can not be modified!")
          .parameter("id", id)
          .parameter("specialGroup", existingGroup.getSpecialGroup())
          .badRequest();
      throw new CedarBackendException(ar);
    }
  }

  /**
   * The graph layer's refusal of a caller who may not administer the group. The handlers check the
   * same thing first, so this answers only when that check and the write disagree, and it answers as
   * the handlers' own check does rather than as a group that no longer exists.
   */
  private static Response administrationRefused(String id, CedarErrorKey errorKey, String message) {
    return CedarResponse.forbidden().id(id).errorKey(errorKey).message(message).build();
  }

  private static Response groupUpdateTargetDeleted() {
    return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
        .message("The group no longer exists, so the conditional update can not be applied")
        .build();
  }

  @DELETE
  @Timed
  @Path("/{id}")
  @Operation(summary = "Delete a group",
      description = "Remove a group. Only an administrator of the group may change it. The group-update permission every user holds does not gate this on its own. The built-in special groups cannot be deleted.",
      parameters = @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true,
          description = "The group's current ETag, as returned by GET. A write without it is refused with "
              + "428, and a stale one with 412, so a change can not silently overwrite one that "
              + "landed since the group was read.", schema = @Schema(type = "string")))
  @ApiResponses({
      @ApiResponse(responseCode = "204", description = "Deleted"),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The group is a special group"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller does not administer this group"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such group"),
      @ApiResponse(responseCode = "412", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The If-Match value is stale, or the group has since been deleted"),
      @ApiResponse(responseCode = "428", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Deleting a group requires its current ETag in If-Match"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response deleteGroup(
      @Parameter(description = "Group UUID, groups/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.GROUP, id);
    c.must(c.user()).have(GROUP_DELETE);

    GroupServiceSession groupSession = dataServices.getGroupServiceSession(c);
    CedarGroupId gid = CedarGroupId.build(id);
    FolderServerGroup existingGroup = groupSession.findGroupById(gid);

    c.should(existingGroup).be(NonNull).otherwiseNotFound(
        new CedarErrorPack()
            .message("The group can not be found by id!")
            .errorKey(GROUP_NOT_FOUND)
            .operation(CedarOperations.lookup(FolderServerGroup.class, "id", id))
    );

    String specialGroup = existingGroup.getSpecialGroup();
    c.should(specialGroup).be(Null).otherwiseBadRequest(
        new CedarErrorPack()
            .errorKey(SPECIAL_GROUP_CAN_NOT_BE_DELETED)
            .parameter("schema:name", existingGroup.getName())
            .message("The special group '" + specialGroup + "'can not be deleted!")
            .operation(CedarOperations.delete(FolderServerGroup.class, "id", id))
    );

    boolean isAdministrator = groupSession.userAdministersGroup(gid) || c.requireCedarUser().has
        (UPDATE_NOT_ADMINISTERED_GROUP);
    if (!isAdministrator && groupSession.findGroupById(gid) == null) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .message("The group was deleted before this deletion could be applied")
          .build();
    }
    c.should(isAdministrator).be(True).otherwiseForbidden(
        new CedarErrorPack()
            .errorKey(GROUP_CAN_BY_DELETED_ONLY_BY_GROUP_ADMIN)
            .message(DELETE_REFUSED)
            .operation(CedarOperations.delete(FolderServerGroup.class, "id", id))
    );


    String ifMatchHeader = c.getIfMatchHeader();
    String ifMatch = RevisionPreconditionParser.isAbsent(ifMatchHeader) ? null : ifMatchHeader;
    if (ifMatch == null) {
      return CedarResponse.preconditionRequired()
          .message("Deleting a group requires the ETag returned by GET in If-Match")
          .build();
    }
    boolean deleted;
    try {
      deleted = groupSession.deleteGroupById(gid, RevisionPreconditionParser.parse(ifMatch));
    } catch (GroupAdministrationRefusedException e) {
      return administrationRefused(id, GROUP_CAN_BY_DELETED_ONLY_BY_GROUP_ADMIN, DELETE_REFUSED);
    } catch (RevisionConflictException e) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
          .message("The group has been updated since it was read")
          .build();
    }
    if (!deleted) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .message("The group was deleted before this deletion could be applied")
          .build();
    }

    searchPermissionEnqueueService().groupDeleted(id);

    return Response.noContent().build();
  }

  @GET
  @Timed
  @Path("/membership/me")
  @Operation(summary = "List the caller's groups",
      description = "Return the groups the authenticated caller belongs to or administers, ordered by identifier, "
          + "each with the caller's own relationships to it. System permissions do not imply either relationship. "
          + "No other user's information is returned.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The caller's groups",
          content = @Content(schema = @Schema(ref = "#/components/schemas/GroupCallerGroups")),
          headers = @Header(name = "Cache-Control", description = "private, no-store", schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "403", description = "The caller lacks the group read permission", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", description = "Internal server error", content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response getCallerGroups() throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(GROUP_READ);
    List<CallerGroup> groups = dataServices.getGroupServiceSession(c).findCallerGroups();
    return Response.ok(Map.of("groups", groups)).header(HttpHeaders.CACHE_CONTROL, "private, no-store").build();
  }

  @GET
  @Timed
  @Path("/{id}/membership/me")
  @Operation(summary = "Get the caller's group membership",
      description = "Return only the authenticated caller's member and administrator relationships. "
          + "A caller with neither relationship receives two false flags. System permissions do not imply either relationship. "
          + "No other user's information is returned. This response is not a validator for group writes.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The caller's own relationships",
          content = @Content(schema = @Schema(ref = "#/components/schemas/GroupCallerMembership")),
          headers = @Header(name = "Cache-Control", description = "private, no-store", schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", description = "Invalid group selector", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "403", description = "The caller lacks the group read permission", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "404", description = "No such group", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", description = "Internal server error", content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response getCallerMembership(
      @Parameter(description = "Group UUID, groups/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.GROUP, id);
    c.must(c.user()).have(GROUP_READ);
    GroupCallerMembership membership = dataServices.getGroupServiceSession(c)
        .findCallerMembership(CedarGroupId.build(id));
    c.should(membership).be(NonNull).otherwiseNotFound(
        new CedarErrorPack().message("The group can not be found by id!")
            .errorKey(GROUP_NOT_FOUND)
            .operation(CedarOperations.lookup(FolderServerGroup.class, "id", id)));
    return Response.ok(membership).header(HttpHeaders.CACHE_CONTROL, "private, no-store").build();
  }

  @DELETE
  @Timed
  @Path("/{id}/membership/me")
  @Operation(summary = "Leave a group",
      description = "End the authenticated caller's own membership of the group, and nobody else's. A caller who "
          + "is not a member is answered as if they had just left. An administrator is refused, and gives the role "
          + "up in the membership first. The membership's revision advances, so an update prepared from an "
          + "earlier read is refused with 412.")
  @ApiResponses({
      @ApiResponse(responseCode = "204", description = "The caller is not a member of the group"),
      @ApiResponse(responseCode = "400", description = "Invalid group selector, or the group is a special group", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "403", description = "The caller lacks the group update permission", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "404", description = "No such group", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "409", description = "The caller administers the group", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", description = "Internal server error", content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response leaveGroup(
      @Parameter(description = "Group UUID, groups/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.GROUP, id);
    c.must(c.user()).have(GROUP_UPDATE);
    GroupDeparture departure = dataServices.getGroupServiceSession(c).leaveGroup(CedarGroupId.build(id));
    if (departure == GroupDeparture.LEFT) {
      searchPermissionEnqueueService().groupMembersUpdated(id);
    }
    return switch (departure) {
      case LEFT, NOT_A_MEMBER -> Response.noContent().build();
      case ADMINISTRATOR -> CedarResponse.conflict().id(id).errorKey(GROUP_USERS_NOT_UPDATED)
          .message("An administrator gives up the role before leaving the group").build();
      case BUILT_IN -> CedarResponse.badRequest().id(id).errorKey(GROUP_USERS_NOT_UPDATED)
          .message("Special groups can not be left").build();
      case NO_SUCH_GROUP -> CedarResponse.notFound().id(id).errorKey(GROUP_NOT_FOUND)
          .message("The group can not be found by id!").build();
    };
  }

  @GET
  @Timed
  @Path("/{id}/administrators")
  @Operation(summary = "List the names of a group's administrators",
      description = "Return who runs the group, by first and last name alone. Restricted to the group's members and "
          + "administrators. Every user belongs to the built-in group, so its members are refused too. No "
          + "identifier, email address or other member is returned.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The administrators' names",
          content = @Content(schema = @Schema(ref = "#/components/schemas/GroupAdministrators")),
          headers = @Header(name = "Cache-Control", description = "private, no-store", schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", description = "Invalid group selector", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "403", description = "The caller does not belong to this group", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "404", description = "No such group", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", description = "Internal server error", content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response getGroupAdministrators(
      @Parameter(description = "Group UUID, groups/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.GROUP, id);
    c.must(c.user()).have(GROUP_READ);
    GroupServiceSession groupSession = dataServices.getGroupServiceSession(c);
    CedarGroupId gid = CedarGroupId.build(id);
    c.should(groupSession.findGroupById(gid)).be(NonNull).otherwiseNotFound(
        new CedarErrorPack().message("The group can not be found by id!")
            .errorKey(GROUP_NOT_FOUND)
            .operation(CedarOperations.lookup(FolderServerGroup.class, "id", id)));
    List<GroupAdministrator> administrators = groupSession.findGroupAdministrators(gid);
    if (administrators == null) {
      return CedarResponse.forbidden().id(id)
          .message("Only the members of a group can read who administers it").build();
    }
    return Response.ok(Map.of("administrators", administrators))
        .header(HttpHeaders.CACHE_CONTROL, "private, no-store").build();
  }

  @GET
  @Timed
  @Path("/{id}/users")
  @Operation(summary = "List a group's members",
      description = "Return the group's members and its administrators. Restricted to the group's "
          + "own administrators, because each entry names a member and their email address; "
          + "belonging to the group does not confer it. The ETag is over the membership, so it is "
          + "what a membership update must supply, not the group's own.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The group's members and administrators",
          content = @Content(schema = @Schema(implementation = CedarGroupUsers.class)),
          headers = @Header(name = "ETag", description = "\"Strong validator for the membership's current revision.\"",
              schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", description = "Invalid group selector", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller does not administer this group"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such group"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getGroupMembers(
      @Parameter(description = "Group UUID, groups/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.GROUP, id);
    c.must(c.user()).have(GROUP_READ);

    GroupServiceSession groupSession = dataServices.getGroupServiceSession(c);
    CedarGroupId gid = CedarGroupId.build(id);

    FolderServerGroup group = groupSession.findGroupById(gid);
    c.should(group).be(NonNull).otherwiseNotFound(
        new CedarErrorPack()
            .message("The group can not be found by id!")
            .errorKey(GROUP_NOT_FOUND)
            .operation(CedarOperations.lookup(FolderServerGroup.class, "id", id))
    );

    // Only an administrator of this group may read who is in it. GROUP_READ is held by every
    // account, so it gates nothing on its own, and a roster names each member with their email
    // address. Belonging to the group is deliberately not enough: every account belongs to the
    // everybody group, so admitting members would leave the deployment's whole user directory
    // readable by anyone with a login, which is the disclosure this check exists to close. The
    // override is the same one the write handlers honour, held only by the built-in administrator;
    // it is named for updating and is reused here so that one role continues to describe every
    // group a deployment's operator may reach.
    boolean isAdministrator = groupSession.userAdministersGroup(gid) || c.requireCedarUser().has(UPDATE_NOT_ADMINISTERED_GROUP);
    c.should(isAdministrator).be(True).otherwiseForbidden(
        new CedarErrorPack()
            .errorKey(GROUP_MEMBERS_CAN_BE_READ_ONLY_BY_GROUP_ADMIN)
            .message("Only the administrators can read the group members!")
            .operation(CedarOperations.list(FolderServerGroup.class, "id", id))
    );

    VersionedGroupUsers groupUsers = groupSession.findVersionedGroupUsers(gid);
    c.should(groupUsers).be(NonNull).otherwiseInternalServerError(
        new CedarErrorPack()
            .message("There was an error while listing the group users!")
            .operation(CedarOperations.list(FolderServerGroup.class, "id", id))
    );

    return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(groupUsers.revision()))
        .entity(groupUsers.content()).build();
  }

  @PUT
  @Timed
  @Path("/{id}/users")
  @Operation(summary = "Replace a group's members",
      description = "Set who belongs to the group and who administers it. This replaces the "
          + "membership rather than adding to it. Only an administrator of the group may change it. "
          + "The group-update permission every user holds does not gate this on its own. The built-in "
          + "special groups cannot be changed.",
      parameters = @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true,
          description = "The membership's current ETag, as returned by the members listing. A write "
              + "without it is refused with 428, and a stale one with 412.",
          schema = @Schema(type = "string")))
  @RequestBody(description = "The complete replacement membership", required = true,
      content = @Content(mediaType = MediaType.APPLICATION_JSON,
          schema = @Schema(implementation = CedarGroupUsersRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The membership as updated",
          content = @Content(schema = @Schema(implementation = CedarGroupUsers.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The membership in the body is not well formed, or the group is a special group"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller does not administer this group"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such group"),
      @ApiResponse(responseCode = "412", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The If-Match value is stale, or the group has since been deleted"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The request Content-Type is not application/json"),
      @ApiResponse(responseCode = "428", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Changing a membership requires its current ETag in If-Match"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response updateGroupMembers(
      @Parameter(description = "Group UUID, groups/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.GROUP, id);
    c.must(c.user()).have(GROUP_UPDATE);

    GroupServiceSession groupSession = dataServices.getGroupServiceSession(c);
    CedarGroupId gid = CedarGroupId.build(id);

    FolderServerGroup group = groupSession.findGroupById(gid);
    c.should(group).be(NonNull).otherwiseNotFound(
        new CedarErrorPack()
            .message("The group can not be found by id!")
            .errorKey(GROUP_NOT_FOUND)
            .operation(CedarOperations.lookup(FolderServerGroup.class, "id", id))
    );
    requireNonSpecialGroup(group, gid);

    boolean isAdministrator = groupSession.userAdministersGroup(gid) || c.requireCedarUser().has
        (UPDATE_NOT_ADMINISTERED_GROUP);
    c.should(isAdministrator).be(True).otherwiseForbidden(
        new CedarErrorPack()
            .errorKey(GROUP_CAN_BY_MODIFIED_ONLY_BY_GROUP_ADMIN)
            .message(UPDATE_REFUSED)
            .operation(CedarOperations.update(FolderServerGroup.class, "id", id))
    );

    String ifMatchHeader = c.getIfMatchHeader();
    String ifMatch = RevisionPreconditionParser.isAbsent(ifMatchHeader) ? null : ifMatchHeader;
    if (ifMatch == null) {
      return CedarResponse.preconditionRequired()
          .id(id)
          .errorKey(GROUP_USERS_NOT_UPDATED)
          .message("Replacing group membership requires the ETag returned by GET in If-Match")
          .build();
    }
    RevisionPrecondition precondition = RevisionPreconditionParser.parse(ifMatch);

    CedarRequestBody requestBody = c.request().getRequestBody();
    CedarGroupUsersRequest usersRequest = requestBody.convert(CedarGroupUsersRequest.class);

    BackendCallResult<VersionedGroupUsers> backendCallResult;
    try {
      backendCallResult = groupSession.updateGroupUsers(gid, usersRequest, precondition);
    } catch (RevisionConflictException e) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .id(id)
          .errorKey(GROUP_USERS_NOT_UPDATED)
          .message("The group membership has been updated since it was read")
          .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
          .build();
    }
    c.must(backendCallResult).be(Successful);

    //TODO: check if this was a real update in members
    searchPermissionEnqueueService().groupMembersUpdated(id);

    VersionedGroupUsers updatedGroupUsers = present(backendCallResult.getPayload(),
        "The membership update of the group " + id + " succeeded without a result");
    return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(updatedGroupUsers.revision()))
        .entity(updatedGroupUsers.content()).build();
  }

  @PATCH
  @Timed
  @Path("/{id}")
  @Consumes(CONTENT_TYPE_APPLICATION_MERGE_PATCH_JSON)
  @Operation(summary = "Change part of a group",
      description = "Change a group's name or description with a JSON merge patch, leaving anything "
          + "the patch does not mention alone. Only an administrator of the group may change it. The group-update permission every user holds does not gate this on its own. The built-in special groups cannot be "
          + "changed.",
      parameters = @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true,
          description = "The group's current ETag, as returned by GET. A write without it is refused with "
              + "428, and a stale one with 412, so a change can not silently overwrite one that "
              + "landed since the group was read.", schema = @Schema(type = "string")))
  @RequestBody(description = "The group properties to replace or remove", required = true,
      content = @Content(mediaType = CONTENT_TYPE_APPLICATION_MERGE_PATCH_JSON,
          schema = @Schema(ref = "#/components/schemas/GroupPatchRequest")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The group as patched",
          content = @Content(schema = @Schema(ref = "#/components/schemas/Group")),
          headers = @Header(name = "ETag", description = "Strong validator for the group's current revision.", schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The patch is not well formed, or the group is a special group"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The caller does not administer this group"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such group"),
      @ApiResponse(responseCode = "412", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The If-Match value is stale, or the group has since been deleted"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The request Content-Type is not application/merge-patch+json"),
      @ApiResponse(responseCode = "428", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Patching a group requires its current ETag in If-Match"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response patchGroup(
      @Parameter(description = "Group UUID, groups/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.GROUP, id);
    c.must(c.user()).have(GROUP_UPDATE);

    c.must(c.request()).be(JsonMergePatch);
    CedarRequestBody requestBody = c.request().getRequestBody()
        .mustHaveOnly("schema:name", "schema:description");

    if (requestBody.asJson() == null || !requestBody.asJson().isObject() || requestBody.asJson().isEmpty()) {
      return CedarResponse.badRequest().message("A group merge patch must be an object with at least one property")
          .build();
    }

    GroupServiceSession groupSession = dataServices.getGroupServiceSession(c);
    CedarGroupId gid = CedarGroupId.build(id);

    // Look the group up before asking for a precondition: a write to a group that does not exist was
    // told to send If-Match, as if there were something to send it for. A conditional write to one is
    // a write to a group that has since gone.
    String ifMatch = c.getIfMatchHeader();
    boolean conditional = !RevisionPreconditionParser.isAbsent(ifMatch);
    FolderServerGroup existingGroup = groupSession.findGroupById(gid);
    if (existingGroup == null) {
      if (conditional) {
        return groupUpdateTargetDeleted();
      }
      c.should(existingGroup).be(NonNull).otherwiseNotFound(
          new CedarErrorPack()
              .message("The group can not be found by id!")
              .errorKey(GROUP_NOT_FOUND)
              .operation(CedarOperations.lookup(FolderServerGroup.class, "id", id))
      );
    }
    String presentIfMatch = conditional ? ifMatch : null;
    if (presentIfMatch == null) {
      return CedarResponse.preconditionRequired()
          .message("Updating a group requires the ETag returned by GET in If-Match")
          .build();
    }
    RevisionPrecondition precondition = RevisionPreconditionParser.parse(presentIfMatch);
    requireNonSpecialGroup(existingGroup, gid);

    // Only an administrator of this group may change it. As in updateGroup, GROUP_UPDATE alone gates
    // nothing since every user holds it.
    boolean isAdministrator = groupSession.userAdministersGroup(gid) || c.requireCedarUser().has(UPDATE_NOT_ADMINISTERED_GROUP);
    if (!isAdministrator && groupSession.findGroupById(gid) == null) {
      return groupUpdateTargetDeleted();
    }
    c.should(isAdministrator).be(True).otherwiseForbidden(
        new CedarErrorPack()
            .errorKey(GROUP_CAN_BY_MODIFIED_ONLY_BY_GROUP_ADMIN)
            .message(UPDATE_REFUSED)
            .operation(CedarOperations.update(FolderServerGroup.class, "id", id))
    );

    requestBody.mustHaveStringValues("schema:name", "schema:description");
    CedarParameter groupName = requestBody.get("schema:name");
    NameLength.check(groupName.stringValue());
    CedarParameter groupDescription = requestBody.get("schema:description");

    // Merge-patch reads an explicit null as "remove this property", but a group must always have a
    // name. Rejecting it here is what the name branch below assumes: it reads a present null as a
    // rename and then lowercases the value, which threw for a null name.
    if (groupName.isPresentAndNull()) {
      CedarAssertionResult ar = new CedarAssertionResult("The group name can not be removed!")
          .parameter("schema:name", "null")
          .parameter("id", id)
          .badRequest();
      throw new CedarBackendException(ar);
    }

    // A present null is already refused for the name, so only a supplied value renames. The
    // description may be nulled: clearing it is a legitimate merge-patch.
    boolean updateName = groupName.stringValue() != null
        && theyDiffer(existingGroup.getName(), groupName.stringValue());
    boolean updateDescription = (groupDescription.stringValue() != null || groupDescription.isPresentAndNull())
        && theyDiffer(existingGroup.getDescription(), groupDescription.stringValue());

    if (!updateName && !updateDescription) {
      VersionedResource<FolderServerGroup> snapshot = groupSession.findVersionedGroupById(gid);
      if (snapshot == null) {
        return groupUpdateTargetDeleted();
      }
      if (!precondition.matches(snapshot.revision())) {
        return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
            .parameter("currentETag", RevisionPreconditionParser.format(snapshot.revision()))
            .message("The group has been updated since it was read")
            .build();
      }
      return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(snapshot.revision()))
          .entity(snapshot.resource()).build();
    }

    // check if the new name is unique
    if (updateName) {
      refuseBuiltInName(groupName.stringValue());
      FolderServerGroup otherGroup = groupSession.findGroupByName(groupName.stringValue());
      checkUniqueness(otherGroup, existingGroup);
    }

    Map<NodeProperty, String> updateFields = new HashMap<>();
    if (updateName) {
      String name = present(groupName.stringValue(), "A rename requires a group name");
      updateFields.put(NodeProperty.NAME, name);
      updateFields.put(NodeProperty.NAME_LOWER, name.toLowerCase(Locale.ROOT));
    }
    if (updateDescription) {
      updateFields.put(NodeProperty.DESCRIPTION, groupDescription.stringValue());
    }
    VersionedResource<FolderServerGroup> updatedGroup;
    try {
      updatedGroup = groupSession.updateGroupById(gid, updateFields, precondition);
    } catch (GroupAdministrationRefusedException e) {
      return administrationRefused(id, GROUP_CAN_BY_MODIFIED_ONLY_BY_GROUP_ADMIN, UPDATE_REFUSED);
    } catch (RevisionConflictException e) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
          .message("The group has been updated since it was read")
          .build();
    } catch (RuntimeException e) {
      // As with a create, two renames to one name can both pass the lookup above, and the graph's
      // unique constraint refuses the second write.
      if (!isGroupNameConstraintViolation(e)) {
        throw e;
      }
      throw groupNameTaken(groupName.stringValue());
    }

    if (updatedGroup == null) {
      return groupUpdateTargetDeleted();
    }

    return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(updatedGroup.revision()))
        .entity(updatedGroup.resource()).build();
  }

  /** The refusal of a create or rename whose name the graph's unique constraint found already taken. */
  private static CedarBackendException groupNameTaken(@Nullable String name) {
    return new CedarBackendException(new CedarAssertionResult(
        "There is a group with the same name present in the system. Group names must be unique!")
        .parameter("schema:name", name)
        .errorKey(CedarErrorKey.GROUP_ALREADY_PRESENT)
        .conflict());
  }

  /** Whether the graph refused a write because another group already holds the lowercased name. */
  private static boolean isGroupNameConstraintViolation(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
      if (cause instanceof ClientException clientException && clientException.code() != null
          && clientException.code().endsWith("ConstraintValidationFailed") && clientException.getMessage() != null
          && clientException.getMessage().contains("`" + NodeLabel.SimpleLabel.GROUP + "`")
          && clientException.getMessage().contains(Neo4JUtil.escapePropertyName(NodeProperty.NAME_LOWER.getValue()))) {
        return true;
      }
    }
    return false;
  }

  private static boolean theyDiffer(@Nullable String v1, @Nullable String v2) {
    return !Objects.equals(v1, v2);
  }

  public static final class GroupPage extends PagedListResponse {
    private final FolderServerGroupListResponse rows;

    GroupPage(FolderServerGroupListResponse rows, String url, long total, int limit, int offset) {
      this.rows = rows;
      page(url, total, limit, offset, false);
    }

    public List<FolderServerGroup> getGroups() {
      return rows.getGroups();
    }
  }

}
