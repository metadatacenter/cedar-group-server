package org.metadatacenter.cedar.group.resources;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiContractTest {

  @Test
  void groupBodiesAndResponsesAreTyped() throws IOException {
    JsonNode spec = readSpec();
    assertBody(spec, "/groups", "post", "application/json", "GroupWriteRequest");
    assertBody(spec, "/groups/{id}", "put", "application/json", "GroupWriteRequest");
    assertBody(spec, "/groups/{id}", "patch", "application/merge-patch+json", "GroupPatchRequest");
    assertBody(spec, "/groups/{id}/users", "put", "application/json", "GroupMembershipRequest");

    assertResponse(spec, "/groups", "get", "200", "GroupList");
    assertResponse(spec, "/groups", "post", "201", "Group");
    assertResponse(spec, "/groups/{id}", "get", "200", "Group");
    assertResponse(spec, "/groups/{id}", "put", "200", "Group");
    assertResponse(spec, "/groups/{id}", "patch", "200", "Group");
    assertResponse(spec, "/groups/{id}/users", "get", "200", "GroupMembership");
    assertResponse(spec, "/groups/{id}/membership/me", "get", "200", "GroupCallerMembership");
    JsonNode caller = spec.at("/components/schemas/GroupCallerMembership");
    assertEquals(2, caller.path("properties").size());
    assertEquals(2, caller.path("required").size());
    assertEquals("boolean", caller.at("/properties/member/type").asText());
    assertEquals("boolean", caller.at("/properties/administrator/type").asText());
    assertFalse(caller.path("additionalProperties").asBoolean(true));
    assertResponse(spec, "/groups/membership/me", "get", "200", "GroupCallerGroups");
    JsonNode own = spec.at("/components/schemas/GroupCallerGroup");
    assertEquals(3, own.path("properties").size());
    assertEquals(3, own.path("required").size());
    assertFalse(own.path("additionalProperties").asBoolean(true));
    assertResponse(spec, "/groups/{id}/administrators", "get", "200", "GroupAdministrators");
    JsonNode administrator = spec.at("/components/schemas/GroupAdministrator");
    assertEquals(2, administrator.path("properties").size());
    assertTrue(administrator.path("properties").has("firstName") && administrator.path("properties").has("lastName"));
    assertFalse(administrator.path("additionalProperties").asBoolean(true));
    JsonNode leave = spec.path("paths").path("/groups/{id}/membership/me").path("delete");
    for (String status : new String[]{"204", "400", "401", "403", "404", "409"}) {
      assertTrue(leave.path("responses").has(status), status);
    }
    assertResponse(spec, "/groups/{id}/users", "put", "200", "GroupMembership");

    assertTrue(spec.at("/components/schemas/GroupWriteRequest/required").toString().contains("schema:name"));
    // A write body is a closed contract: the handler refuses a property it does not accept, so the
    // schema states it rather than leaving a client to find out by being answered 400.
    assertFalse(spec.at("/components/schemas/GroupWriteRequest/additionalProperties").asBoolean(true),
        "GroupWriteRequest must be declared closed");
    assertFalse(spec.at("/components/schemas/GroupPatchRequest/additionalProperties").asBoolean(true),
        "GroupPatchRequest must be declared closed");
    assertTrue(spec.at("/components/schemas/GroupMembership/properties/users/items/$ref").asText()
        .endsWith("/GroupMember"));
    assertTrue(spec.at("/components/schemas/GroupMembershipRequest/properties/users/items/$ref").asText()
        .endsWith("/GroupMemberRequest"));
    // A listing answers with the user's name and email beside the identifier; a write states the
    // identifier alone, and the two schemas differ so that the write does not appear to set them.
    assertTrue(spec.at("/components/schemas/GroupMember/properties/user/$ref").asText()
        .endsWith("/CedarUserReference"));
    assertTrue(spec.at("/components/schemas/GroupMemberRequest/properties/user/$ref").asText()
        .endsWith("/CedarUserIdReference"));
    assertFalse(spec.at("/components/schemas/CedarUserIdReference/properties").has("email"));
    JsonNode groupProperties = spec.at("/components/schemas/Group/properties");
    assertTrue(groupProperties.has("pav:createdOn"));
    assertTrue(groupProperties.has("pav:lastUpdatedOn"));
    assertTrue(groupProperties.has("pav:createdBy"));
    assertTrue(groupProperties.has("oslc:modifiedBy"));
    assertFalse(groupProperties.has("createdOn"));
    assertFalse(groupProperties.has("lastUpdatedOn"));
  }

  private static void assertBody(JsonNode spec, String path, String method, String mediaType, String schema) {
    JsonNode body = spec.path("paths").path(path).path(method).path("requestBody");
    assertTrue(body.path("required").asBoolean(), path + " " + method);
    assertEquals("#/components/schemas/" + schema,
        body.path("content").path(mediaType).path("schema").path("$ref").asText());
  }

  private static void assertResponse(JsonNode spec, String path, String method, String status, String schema) {
    assertEquals("#/components/schemas/" + schema,
        spec.path("paths").path(path).path(method).path("responses").path(status)
            .path("content").path("application/json").path("schema").path("$ref").asText());
  }

  private static JsonNode readSpec() throws IOException {
    try (InputStream input = OpenApiContractTest.class.getResourceAsStream("/assets/swagger-api/swagger.json")) {
      assertNotNull(input, "generated OpenAPI document");
      return JsonMapper.STRICT_MAPPER.readTree(input);
    }
  }
}
