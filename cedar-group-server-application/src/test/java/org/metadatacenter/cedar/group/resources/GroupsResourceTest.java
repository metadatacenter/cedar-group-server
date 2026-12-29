package org.metadatacenter.cedar.group.resources;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.RepeatedTest;
import org.metadatacenter.cedar.group.GroupServerApplication;
import org.metadatacenter.cedar.group.GroupServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentSource;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.security.model.auth.CedarGroupUserRequest;
import org.metadatacenter.server.security.model.auth.CedarGroupUsersRequest;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.Values;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Endpoint tests for the group resource against an in-process Neo4j. Authentication is served by
 * the in-memory user service; the graph is seeded with the global objects and test users, so the
 * queries below run against the real Cypher layer.
 */
@Tag("integration")
public class GroupsResourceTest {

  static {
    // Must run before the test support boots the server, which reads the Neo4j env vars.
    // OS-assigned server ports, so the test instance never collides with a running dev server.
    // Redis is redirected to a dead port: queue writes are best-effort, and this enforces that
    // no endpoint under test ever depends on a live Redis.
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_GROUP_HTTP_PORT", "0",
        "CEDAR_GROUP_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1"));
  }

  public static final DropwizardTestSupport<GroupServerConfiguration> SERVER =
      new DropwizardTestSupport<>(GroupServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  private static String authHeaderAdmin;
  private static String authHeaderUser1;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_GROUP);
    CedarConfig cedarConfig = CedarConfig.getInstance(environment);

    TestAuthUtil.installInMemoryUserService(cedarConfig);
    authHeaderAdmin = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);
    authHeaderUser1 = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);

    EmbeddedCedarNeo4j.seed(cedarConfig);
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
  }

  private HttpResponse<String> request(String method, String path, String body, String authHeader) throws Exception {
    return request(method, path, body, authHeader, "application/json");
  }

  private HttpResponse<String> request(String method, String path, String body, String authHeader,
                                       String contentType) throws Exception {
    return request(method, path, body, authHeader, contentType, null);
  }

  private HttpResponse<String> request(String method, String path, String body, String authHeader,
                                       String contentType, String ifMatch) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Content-Type", contentType);
    if (authHeader != null) {
      builder.header("Authorization", authHeader);
    }
    if (ifMatch != null) {
      builder.header("If-Match", ifMatch);
    }
    if (body == null) {
      builder.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      builder.method(method, HttpRequest.BodyPublishers.ofString(body));
    }
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private String createGroup(String name, String description) throws Exception {
    HttpResponse<String> created = request("POST", "/groups",
        "{\"schema:name\": \"" + name + "\", \"schema:description\": \"" + description + "\"}", authHeaderAdmin);
    Assertions.assertEquals(201, created.statusCode(), "fixture group was not created: " + created.body());
    return JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText();
  }

  /** The membership a listing reports, as the request that would establish it unchanged. */
  private static String asMembershipRequest(String membershipListing) throws Exception {
    CedarGroupUsersRequest request = new CedarGroupUsersRequest();
    for (JsonNode member : JsonMapper.STRICT_MAPPER.readTree(membershipListing).get("users")) {
      request.getUsers().add(new CedarGroupUserRequest(
          new ResourcePermissionUser(member.get("user").get("@id").asText()),
          member.get("administrator").asBoolean(),
          member.get("member").asBoolean()));
    }
    return JsonMapper.STRICT_MAPPER.writeValueAsString(request);
  }

  private static String encode(String id) {
    return URLEncoder.encode(id, StandardCharsets.UTF_8);
  }

  /**
   * The search-permission events the outbox holds for a group, pending or quarantined. A group's
   * deletion and a change to its membership each append one, and the search worker re-projects who
   * may find every resource shared with the group from it. Nothing drains the outbox in this suite,
   * so a count taken before and after a request shows exactly what that request appended.
   */
  private static long searchPermissionEvents(String groupId, String eventType) {
    String uri = "bolt://" + CedarEnvironmentSource.get("CEDAR_NEO4J_HOST") + ":"
        + CedarEnvironmentSource.get("CEDAR_NEO4J_BOLT_PORT");
    try (Driver driver = GraphDatabase.driver(uri, AuthTokens.none()); Session session = driver.session()) {
      return session.run("MATCH (e) WHERE (e:CedarSearchPermissionOutbox OR e:CedarSearchPermissionOutboxDeadLetter)"
              + " AND e.resourceId = $id AND e.eventType = $type RETURN count(e) AS n",
          Values.parameters("id", groupId, "type", eventType)).single().get("n").asLong();
    }
  }

  /** The graph can not index a very long name, and answered one with a 500. */
  @Test
  public void aGroupNameTooLongToStoreIsRefused() throws Exception {
    String longest = java.util.UUID.randomUUID() + "n".repeat(964);
    String path = "/groups/" + encode(createGroup(longest, ""));
    String etag = request("GET", path, null, authHeaderAdmin).headers().firstValue("ETag").orElseThrow();
    String body = "{\"schema:name\":\"" + longest + "n\",\"schema:description\":\"\"}";
    for (String method : java.util.List.of("POST", "PUT", "PATCH")) {
      HttpResponse<String> refused = request(method, method.equals("POST") ? "/groups" : path, body, authHeaderAdmin,
          method.equals("PATCH") ? "application/merge-patch+json" : "application/json", etag);
      Assertions.assertEquals(400, refused.statusCode(), method + ": " + refused.body());
      Assertions.assertEquals(1000, JsonMapper.STRICT_MAPPER.readTree(refused.body())
          .path("parameters").path("maximumLength").asInt(), refused.body());
    }
    Assertions.assertEquals(longest, JsonMapper.STRICT_MAPPER.readTree(
        request("GET", path, null, authHeaderAdmin).body()).path("schema:name").asText());
  }

  @Test
  public void nonStringNamesAndDescriptionsNeverChangeStoredGroups() throws Exception {
    String id = createGroup("String contract " + java.util.UUID.randomUUID(), "");
    String path = "/groups/" + encode(id);
    HttpResponse<String> before = request("GET", path, null, authHeaderAdmin);
    String etag = before.headers().firstValue("ETag").orElseThrow();
    JsonNode stored = JsonMapper.STRICT_MAPPER.readTree(before.body());
    long count = JsonMapper.STRICT_MAPPER.readTree(request("GET", "/groups?limit=1", null, authHeaderAdmin).body())
        .path("totalCount").asLong();
    for (String property : java.util.List.of("schema:name", "schema:description")) {
      for (String invalid : java.util.List.of("{}", "[]", "123", "true")) {
        var body = JsonMapper.STRICT_MAPPER.createObjectNode();
        body.put("schema:name", "Rejected " + java.util.UUID.randomUUID());
        body.put("schema:description", "");
        body.set(property, JsonMapper.STRICT_MAPPER.readTree(invalid));
        for (String method : java.util.List.of("POST", "PUT", "PATCH")) {
          String type = method.equals("PATCH") ? "application/merge-patch+json" : "application/json";
          HttpResponse<String> response = request(method, method.equals("POST") ? "/groups" : path,
              body.toString(), authHeaderAdmin, type, etag);
          Assertions.assertEquals(400, response.statusCode(), method + " " + property + "=" + invalid + response.body());
          Assertions.assertEquals(400, JsonMapper.STRICT_MAPPER.readTree(response.body()).path("statusCode").asInt());
          HttpResponse<String> after = request("GET", path, null, authHeaderAdmin);
          Assertions.assertEquals(etag, after.headers().firstValue("ETag").orElseThrow());
          Assertions.assertEquals(stored, JsonMapper.STRICT_MAPPER.readTree(after.body()));
          Assertions.assertEquals(count, JsonMapper.STRICT_MAPPER.readTree(
              request("GET", "/groups?limit=1", null, authHeaderAdmin).body()).path("totalCount").asLong());
        }
      }
    }
    HttpResponse<String> cleared = request("PATCH", path, "{\"schema:description\":null}", authHeaderAdmin,
        "application/merge-patch+json", etag);
    Assertions.assertEquals(200, cleared.statusCode(), cleared.body());
    Assertions.assertTrue(JsonMapper.STRICT_MAPPER.readTree(cleared.body()).path("schema:description").isNull());
  }

  @Test
  public void groupWritesRequireJson() throws Exception {
    Assertions.assertEquals(415, request("POST", "/groups", "{}", authHeaderAdmin, "text/plain").statusCode());
  }

  @Test
  public void groupsUseBoundedStablePages() throws Exception {
    createGroup("Paged " + UUID.randomUUID(), "paging");
    HttpResponse<String> response = request("GET", "/groups?limit=1", null, authHeaderAdmin);
    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode first = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals(1, first.path("groups").size());
    Assertions.assertTrue(first.path("totalCount").asInt() > 1);
    Assertions.assertEquals(1, first.path("request").path("limit").asInt());
    String next = URI.create(first.path("paging").path("next").asText()).getRawQuery();
    JsonNode second = JsonMapper.STRICT_MAPPER.readTree(request("GET", "/groups?" + next, null, authHeaderAdmin).body());
    Assertions.assertNotEquals(first.path("groups").get(0).path("@id"), second.path("groups").get(0).path("@id"));
    Assertions.assertEquals(1, second.path("currentOffset").asInt());
    JsonNode beyond = JsonMapper.STRICT_MAPPER.readTree(request("GET", "/groups?offset=2147483647", null, authHeaderAdmin).body());
    Assertions.assertEquals(0, beyond.path("groups").size());
    for (String query : java.util.List.of("limit=0", "limit=501", "offset=-1", "page=2", "page_size=2")) {
      Assertions.assertEquals(400, request("GET", "/groups?" + query, null, authHeaderAdmin).statusCode(), query);
    }
  }

  @Test
  public void pagingLinksKeepTheHttpsOriginForwardedByIngress() throws Exception {
    createGroup("Forwarded " + UUID.randomUUID(), "https paging");
    HttpRequest forwarded = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/groups?limit=1"))
        .header("Authorization", authHeaderAdmin)
        .header("X-Forwarded-Proto", "https")
        .header("X-Forwarded-Host", "group.example.org")
        .header("X-Forwarded-Port", "443")
        .GET()
        .build();
    HttpResponse<String> response = CLIENT.send(forwarded, HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode paging = JsonMapper.STRICT_MAPPER.readTree(response.body()).path("paging");
    Assertions.assertFalse(paging.path("next").asText("").isBlank(), "paging must include a next link: " + paging);
    for (JsonNode link : paging) {
      if (!link.isTextual() || link.asText().isBlank()) {
        continue;
      }
      URI uri = URI.create(link.asText());
      Assertions.assertEquals("https", uri.getScheme(), link.asText());
      Assertions.assertEquals("group.example.org", uri.getHost(), link.asText());
    }
  }

  @Test
  public void groupAliasesShareReadsRevisionsAndAuthorization() throws Exception {
    String id = createGroup("Addressing " + UUID.randomUUID(), "aliases");
    String uuid = id.substring(id.lastIndexOf('/') + 1);
    for (String suffix : List.of("", "/users", "/membership/me")) {
      HttpResponse<String> full = request("GET", "/groups/" + encode(id) + suffix, null, authHeaderAdmin);
      Assertions.assertEquals(200, full.statusCode(), full.body());
      for (String alias : List.of(uuid, "groups/" + uuid)) {
        String path = "/groups/" + encode(alias) + suffix;
        HttpResponse<String> shortRead = request("GET", path, null, authHeaderAdmin);
        Assertions.assertEquals(200, shortRead.statusCode(), shortRead.body());
        Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(full.body()),
            JsonMapper.STRICT_MAPPER.readTree(shortRead.body()), path);
        Assertions.assertEquals(full.headers().firstValue("ETag"), shortRead.headers().firstValue("ETag"), path);
        Assertions.assertEquals(401, request("GET", path, null, null).statusCode(), path);
      }
    }
    Assertions.assertEquals(403, request("GET", "/groups/" + uuid + "/users", null, authHeaderUser1).statusCode());
    HttpResponse<String> membership = request("GET", "/groups/" + uuid + "/membership/me", null, authHeaderUser1);
    Assertions.assertEquals(200, membership.statusCode(), membership.body());
    Assertions.assertEquals(request("GET", "/groups/" + encode(id) + "/membership/me", null, authHeaderUser1).body(),
        membership.body());
  }

  @Test
  public void groupAliasesShareConditionalWritesMembershipAndDeletion() throws Exception {
    String id = createGroup("Addressed mutations " + UUID.randomUUID(), "aliases");
    String full = "/groups/" + encode(id);
    String shortPath = "/groups/" + id.substring(id.lastIndexOf('/') + 1);
    String typed = "/groups/" + encode("groups/" + id.substring(id.lastIndexOf('/') + 1));
    HttpResponse<String> before = request("GET", full, null, authHeaderAdmin);
    String etag = before.headers().firstValue("ETag").orElseThrow();
    String replacement = "{\"schema:name\":\"Addressed renamed " + UUID.randomUUID()
        + "\",\"schema:description\":\"updated\"}";
    Assertions.assertEquals(428, request("PUT", shortPath, replacement, authHeaderAdmin).statusCode());
    Assertions.assertEquals(403, request("PUT", shortPath, replacement, authHeaderUser1,
        "application/json", etag).statusCode());
    HttpResponse<String> updated = request("PUT", shortPath, replacement, authHeaderAdmin, "application/json", etag);
    Assertions.assertEquals(200, updated.statusCode(), updated.body());
    Assertions.assertEquals(id, JsonMapper.STRICT_MAPPER.readTree(updated.body()).path("@id").asText());
    String patch = "{\"schema:description\":\"patched through a typed selector\"}";
    Assertions.assertEquals(412, request("PATCH", full, patch, authHeaderAdmin,
        "application/merge-patch+json", etag).statusCode());
    HttpResponse<String> patched = request("PATCH", typed, patch, authHeaderAdmin,
        "application/merge-patch+json", updated.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(200, patched.statusCode(), patched.body());
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(patched.body()),
        JsonMapper.STRICT_MAPPER.readTree(request("GET", full, null, authHeaderAdmin).body()));

    HttpResponse<String> users = request("GET", full + "/users", null, authHeaderAdmin);
    String usersEtag = users.headers().firstValue("ETag").orElseThrow();
    String members = asMembershipRequest(users.body());
    Assertions.assertEquals(428, request("PUT", shortPath + "/users", members, authHeaderAdmin).statusCode());
    Assertions.assertEquals(403, request("PUT", shortPath + "/users", members, authHeaderUser1,
        "application/json", usersEtag).statusCode());
    HttpResponse<String> replaced = request("PUT", shortPath + "/users", members, authHeaderAdmin,
        "application/json", usersEtag);
    Assertions.assertEquals(200, replaced.statusCode(), replaced.body());
    Assertions.assertEquals(412, request("PUT", full + "/users", members, authHeaderAdmin,
        "application/json", usersEtag).statusCode());
    Assertions.assertEquals(1, searchPermissionEvents(id, "GROUP_MEMBERS_UPDATED"));

    Assertions.assertEquals(403, request("DELETE", shortPath, null, authHeaderUser1,
        "application/json", "*").statusCode());
    Assertions.assertEquals(412, request("DELETE", shortPath, null, authHeaderAdmin,
        "application/json", etag).statusCode());
    String current = request("GET", full, null, authHeaderAdmin).headers().firstValue("ETag").orElseThrow();
    Assertions.assertEquals(204, request("DELETE", shortPath, null, authHeaderAdmin,
        "application/json", current).statusCode());
    Assertions.assertEquals(404, request("GET", full, null, authHeaderAdmin).statusCode());
    Assertions.assertEquals(1, searchPermissionEvents(id, "GROUP_DELETED"));
  }

  @Test
  public void groupPathsRejectWrongKindSelectorsWithoutReinterpretingFullIris() throws Exception {
    String uuid = UUID.randomUUID().toString();
    for (String suffix : List.of("", "/users", "/membership/me")) {
      Assertions.assertEquals(400, request("GET", "/groups/" + encode("categories/" + uuid) + suffix,
          null, authHeaderAdmin).statusCode());
    }
    for (String method : List.of("PUT", "PATCH", "DELETE")) {
      Assertions.assertEquals(400, request(method, "/groups/" + encode("categories/" + uuid), "{}",
          authHeaderAdmin, method.equals("PATCH") ? "application/merge-patch+json" : "application/json", "*").statusCode());
    }
    Assertions.assertEquals(400, request("PUT", "/groups/" + encode("categories/" + uuid) + "/users",
        "{}", authHeaderAdmin, "application/json", "*").statusCode());
    Assertions.assertEquals(404, request("GET", "/groups/" + uuid, null, authHeaderAdmin).statusCode());
    String id = createGroup("Opaque group " + UUID.randomUUID(), "identity");
    Assertions.assertEquals(404, request("GET", "/groups/" + encode(id.replace("/groups/", "/categories/")),
        null, authHeaderAdmin).statusCode());
  }

  /**
   * A membership change appends one GROUP_MEMBERS_UPDATED event, without which search would go on
   * showing the group's shared resources to a removed member. A refused change appends none.
   */
  @Test
  public void aMembershipChangeAppendsOneSearchPermissionEventAndARefusalNone() throws Exception {
    String groupId = createGroup("Search Event Membership Group " + UUID.randomUUID(), "membership events");
    String usersPath = "/groups/" + encode(groupId) + "/users";
    HttpResponse<String> listing = request("GET", usersPath, null, authHeaderAdmin);
    Assertions.assertEquals(200, listing.statusCode(), listing.body());
    String etag = listing.headers().firstValue("ETag").orElseThrow();
    String unchanged = asMembershipRequest(listing.body());
    Assertions.assertEquals(0, searchPermissionEvents(groupId, "GROUP_MEMBERS_UPDATED"));

    HttpResponse<String> forbidden = request("PUT", usersPath, unchanged, authHeaderUser1, "application/json", etag);
    Assertions.assertEquals(403, forbidden.statusCode(), forbidden.body());
    HttpResponse<String> stale = request("PUT", usersPath, unchanged, authHeaderAdmin, "application/json", "\"9\"");
    Assertions.assertEquals(412, stale.statusCode(), stale.body());
    Assertions.assertEquals(0, searchPermissionEvents(groupId, "GROUP_MEMBERS_UPDATED"),
        "a refused membership change must append no search-permission event");

    HttpResponse<String> changed = request("PUT", usersPath, unchanged, authHeaderAdmin, "application/json", etag);
    Assertions.assertEquals(200, changed.statusCode(), changed.body());
    Assertions.assertEquals(1, searchPermissionEvents(groupId, "GROUP_MEMBERS_UPDATED"),
        "a membership change must append one search-permission event");
    Assertions.assertEquals(0, searchPermissionEvents(groupId, "GROUP_DELETED"));
  }

  /**
   * A group's deletion appends one GROUP_DELETED event, without which search would keep the deleted
   * group's grants indefinitely. A refused deletion appends none.
   */
  @Test
  public void aGroupDeletionAppendsOneSearchPermissionEventAndARefusalNone() throws Exception {
    String groupId = createGroup("Search Event Deletion Group " + UUID.randomUUID(), "deletion events");
    String path = "/groups/" + encode(groupId);

    HttpResponse<String> forbidden = request("DELETE", path, null, authHeaderUser1, "application/json", "\"1\"");
    Assertions.assertEquals(403, forbidden.statusCode(), forbidden.body());
    HttpResponse<String> stale = request("DELETE", path, null, authHeaderAdmin, "application/json", "\"9\"");
    Assertions.assertEquals(412, stale.statusCode(), stale.body());
    Assertions.assertEquals(0, searchPermissionEvents(groupId, "GROUP_DELETED"),
        "a refused deletion must append no search-permission event");

    HttpResponse<String> deleted = request("DELETE", path, null, authHeaderAdmin, "application/json", "\"1\"");
    Assertions.assertEquals(204, deleted.statusCode(), deleted.body());
    Assertions.assertEquals(1, searchPermissionEvents(groupId, "GROUP_DELETED"),
        "a group deletion must append one search-permission event");
    Assertions.assertEquals(0, searchPermissionEvents(groupId, "GROUP_MEMBERS_UPDATED"));
  }

  @Test
  public void everybodyGroupIsPresent() throws Exception {
    HttpResponse<String> response = request("GET", "/groups", null, authHeaderAdmin);
    Assertions.assertEquals(200, response.statusCode());
    Assertions.assertTrue(response.body().contains("Everybody"));
  }

  /**
   * GROUP_READ gates the listing, and every account holds it, so the gate narrows nothing. The
   * listing being open is what lets a user pick a group to share with; roster visibility is
   * restricted separately in {@link GroupsAuthorizationMatrixTest}.
   */
  @Test
  public void groupListingIsOpenToEveryAuthenticatedAccount() throws Exception {
    HttpResponse<String> response = request("GET", "/groups", null, authHeaderUser1);
    Assertions.assertEquals(200, response.statusCode(), response.body());

    HttpResponse<String> anonymous = request("GET", "/groups", null, null);
    Assertions.assertEquals(401, anonymous.statusCode(), anonymous.body());
  }

  @Test
  public void groupLifecycleCreateReadUpdateDelete() throws Exception {
    // Create
    HttpResponse<String> created = request("POST", "/groups",
        "{\"schema:name\": \"Test Group\", \"schema:description\": \"A group created by the integration test\"}",
        authHeaderAdmin);
    Assertions.assertEquals(201, created.statusCode());
    Assertions.assertEquals("\"1\"", created.headers().firstValue("ETag").orElse(null));
    JsonNode group = JsonMapper.STRICT_MAPPER.readTree(created.body());
    String groupId = group.get("@id").asText();

    // Read back
    HttpResponse<String> found = request("GET", "/groups/" + encode(groupId), null, authHeaderAdmin);
    Assertions.assertEquals(200, found.statusCode());
    Assertions.assertEquals("\"1\"", found.headers().firstValue("ETag").orElse(null));
    Assertions.assertEquals("Test Group", JsonMapper.STRICT_MAPPER.readTree(found.body()).get("schema:name").asText());

    // Update
    HttpResponse<String> missingPrecondition = request("PUT", "/groups/" + encode(groupId),
        "{\"schema:name\": \"Test Group Renamed\", \"schema:description\": \"Updated description\"}",
        authHeaderAdmin);
    Assertions.assertEquals(428, missingPrecondition.statusCode(), missingPrecondition.body());

    HttpResponse<String> updated = request("PUT", "/groups/" + encode(groupId),
        "{\"schema:name\": \"Test Group Renamed\", \"schema:description\": \"Updated description\"}",
        authHeaderAdmin, "application/json", "\"1\"");
    Assertions.assertEquals(200, updated.statusCode());
    Assertions.assertEquals("\"2\"", updated.headers().firstValue("ETag").orElse(null));
    Assertions.assertEquals("Test Group Renamed", JsonMapper.STRICT_MAPPER.readTree(updated.body()).get("schema:name").asText());

    HttpResponse<String> staleUpdate = request("PUT", "/groups/" + encode(groupId),
        "{\"schema:name\": \"Stale Group Name\", \"schema:description\": \"stale\"}",
        authHeaderAdmin, "application/json", "\"1\"");
    Assertions.assertEquals(412, staleUpdate.statusCode(), staleUpdate.body());

    // Delete
    HttpResponse<String> staleDelete = request("DELETE", "/groups/" + encode(groupId), null,
        authHeaderAdmin, "application/json", "\"1\"");
    Assertions.assertEquals(412, staleDelete.statusCode(), staleDelete.body());

    HttpResponse<String> deleted = request("DELETE", "/groups/" + encode(groupId), null,
        authHeaderAdmin, "application/json", "\"2\"");
    Assertions.assertEquals(204, deleted.statusCode());

    HttpResponse<String> gone = request("GET", "/groups/" + encode(groupId), null, authHeaderAdmin);
    Assertions.assertEquals(404, gone.statusCode());

    String staleBody = "{\"schema:name\": \"Deleted Group\", \"schema:description\": \"must stay deleted\"}";
    for (String ifMatch : List.of("\"2\"", "*")) {
      HttpResponse<String> stalePut = request("PUT", "/groups/" + encode(groupId), staleBody,
          authHeaderAdmin, "application/json", ifMatch);
      Assertions.assertEquals(412, stalePut.statusCode(), stalePut.body());

      HttpResponse<String> stalePatch = request("PATCH", "/groups/" + encode(groupId),
          "{\"schema:description\": \"must stay deleted\"}", authHeaderAdmin,
          "application/merge-patch+json", ifMatch);
      Assertions.assertEquals(412, stalePatch.statusCode(), stalePatch.body());
    }
  }

  @RepeatedTest(5)
  public void concurrentGroupDeletesConvergeWithoutServerOrPermissionErrors() throws Exception {
    String groupId = createGroup("Concurrent Delete Group " + UUID.randomUUID(),
        "A sacrificial group for the repeated DELETE regression test");
    String path = "/groups/" + encode(groupId);
    HttpResponse<String> current = request("GET", path, null, authHeaderAdmin);
    Assertions.assertEquals(200, current.statusCode(), current.body());
    String etag = current.headers().firstValue("ETag").orElseThrow();

    List<Integer> statuses = concurrentDeleteStatuses(20,
        () -> request("DELETE", path, null, authHeaderAdmin, "application/json", etag).statusCode());

    Assertions.assertEquals(1, statuses.stream().filter(status -> status == 204).count(), statuses::toString);
    Assertions.assertTrue(statuses.stream().allMatch(status -> status == 204 || status == 404 || status == 412),
        () -> "concurrent DELETE returned a non-convergent status: " + statuses);
  }

  private static List<Integer> concurrentDeleteStatuses(int count,
                                                         java.util.concurrent.Callable<Integer> deletion)
      throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(count);
    CountDownLatch ready = new CountDownLatch(count);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> futures = new ArrayList<>(count);
    try {
      for (int i = 0; i < count; i++) {
        futures.add(executor.submit(() -> {
          ready.countDown();
          start.await();
          return deletion.call();
        }));
      }
      Assertions.assertTrue(ready.await(5, TimeUnit.SECONDS));
      start.countDown();
      List<Integer> statuses = new ArrayList<>(count);
      for (Future<Integer> future : futures) {
        statuses.add(future.get());
      }
      return statuses;
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void duplicateGroupNameIsRejected() throws Exception {
    String body = "{\"schema:name\": \"Duplicate Group\", \"schema:description\": \"first\"}";
    HttpResponse<String> first = request("POST", "/groups", body, authHeaderAdmin);
    Assertions.assertEquals(201, first.statusCode());
    HttpResponse<String> second = request("POST", "/groups", body, authHeaderAdmin);
    // 409 Conflict, not 400: the request is well formed and permitted, it collides with existing
    // state. A client can act on that distinction; it could not when both were 400.
    Assertions.assertEquals(409, second.statusCode());
    Assertions.assertTrue(second.body().contains("groupAlreadyPresent"));
  }

  /**
   * The built-in group of every user is stored as Everybody and shown as Everyone, or as Mindenki in
   * Hungarian. A second group of a shown name could not be told from it where a folder is shared.
   */
  @Test
  public void aNameTheBuiltInGroupIsShownByIsRefused() throws Exception {
    String path = "/groups/" + encode(createGroup("Not the built-in group", ""));
    for (String name : java.util.List.of("Everyone", "everyone", " EVERYONE ", "Everybody", "Mindenki")) {
      String body = "{\"schema:name\":\"" + name + "\",\"schema:description\":\"\"}";
      for (String method : java.util.List.of("POST", "PUT", "PATCH")) {
        HttpResponse<String> refused = request(method, method.equals("POST") ? "/groups" : path, body, authHeaderAdmin,
            method.equals("PATCH") ? "application/merge-patch+json" : "application/json", "\"1\"");
        Assertions.assertEquals(409, refused.statusCode(), method + " " + name + ": " + refused.body());
        Assertions.assertTrue(refused.body().contains("groupAlreadyPresent"), refused.body());
      }
    }
    createGroup("Everyone in the imaging core", "a longer name is free");
  }

  @Test
  public void aMissingGroupIsNamedByAnErrorKey() throws Exception {
    String missing = "/groups/" + encode("https://example.org/groups/missing");
    for (String path : java.util.List.of(missing, missing + "/users", missing + "/membership/me")) {
      HttpResponse<String> answer = request("GET", path, null, authHeaderAdmin);
      Assertions.assertEquals(404, answer.statusCode(), path + ": " + answer.body());
      Assertions.assertTrue(answer.body().contains("groupNotFound"), path + ": " + answer.body());
    }
  }

  /**
   * The create looks the name up and then creates the group, so two creates of one name can both pass
   * the lookup. Production closes that race with a unique constraint on the lowercased name, which the
   * embedded graph is seeded with as well, and the request that loses must be told the name is taken
   * rather than that the server failed.
   */
  @RepeatedTest(3)
  public void concurrentCreatesOfOneNameCreateOneGroupAndAnswerTheRestWithConflict() throws Exception {
    String name = "Concurrent Create Group " + UUID.randomUUID();
    String body = "{\"schema:name\": \"" + name + "\", \"schema:description\": \"raced\"}";
    List<String> answers = new ArrayList<>();
    List<Integer> statuses = concurrentDeleteStatuses(10, () -> {
      HttpResponse<String> created = request("POST", "/groups", body, authHeaderAdmin);
      synchronized (answers) {
        answers.add(created.statusCode() + " " + created.body());
      }
      return created.statusCode();
    });

    Assertions.assertEquals(1, statuses.stream().filter(status -> status == 201).count(), answers::toString);
    Assertions.assertTrue(statuses.stream().allMatch(status -> status == 201 || status == 409), answers::toString);
    Assertions.assertTrue(answers.stream().filter(answer -> answer.startsWith("409"))
        .allMatch(answer -> answer.contains("groupAlreadyPresent")), answers::toString);
    long stored = JsonMapper.STRICT_MAPPER.readTree(request("GET", "/groups", null, authHeaderAdmin).body())
        .get("groups").findValuesAsText("schema:name").stream().filter(name::equals).count();
    Assertions.assertEquals(1, stored, "the race left more than one group of that name");
  }

  /**
   * A rename looks the new name up and then writes it, so two renames to one name can both pass the
   * lookup. The unique constraint on the lowercased name refuses the second write, and that caller must
   * be told the name is taken, as a create is, rather than that the server failed.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"PUT", "PATCH"})
  public void concurrentRenamesToOneNameRenameOneGroupAndAnswerTheRestWithConflict(String method) throws Exception {
    String name = "Concurrent Rename Group " + UUID.randomUUID();
    int count = 8;
    List<String> paths = new ArrayList<>();
    List<String> etags = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      String path = "/groups/" + encode(createGroup("Rename Source " + UUID.randomUUID(), "renamed"));
      paths.add(path);
      etags.add(request("GET", path, null, authHeaderAdmin).headers().firstValue("ETag").orElseThrow());
    }
    String body = "{\"schema:name\": \"" + name + "\", \"schema:description\": \"raced\"}";
    String contentType = method.equals("PATCH") ? "application/merge-patch+json" : "application/json";
    java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();
    List<String> answers = new ArrayList<>();
    List<Integer> statuses = concurrentDeleteStatuses(count, () -> {
      int i = next.getAndIncrement();
      HttpResponse<String> renamed = request(method, paths.get(i), body, authHeaderAdmin, contentType, etags.get(i));
      synchronized (answers) {
        answers.add(renamed.statusCode() + " " + renamed.body());
      }
      return renamed.statusCode();
    });

    Assertions.assertEquals(1, statuses.stream().filter(status -> status == 200).count(), answers::toString);
    Assertions.assertTrue(statuses.stream().allMatch(status -> status == 200 || status == 409), answers::toString);
    Assertions.assertTrue(answers.stream().filter(answer -> answer.startsWith("409"))
        .allMatch(answer -> answer.contains("groupAlreadyPresent")), answers::toString);
    long stored = JsonMapper.STRICT_MAPPER.readTree(request("GET", "/groups", null, authHeaderAdmin).body())
        .get("groups").findValuesAsText("schema:name").stream().filter(name::equals).count();
    Assertions.assertEquals(1, stored, "the race left more than one group of that name");
  }

  @Test
  public void emptyPatchIsRejectedButNonemptyNoOpAndNullRemovalRemainValid() throws Exception {
    String path = "/groups/" + encode(createGroup("Patch Content Group", "remove me"));
    HttpResponse<String> before = request("GET", path, null, authHeaderAdmin);
    String etag = before.headers().firstValue("ETag").orElseThrow();
    for (String invalid : List.of("{}", "[]", "null", "42")) {
      HttpResponse<String> rejected = request("PATCH", path, invalid, authHeaderAdmin,
          "application/merge-patch+json", etag);
      Assertions.assertEquals(400, rejected.statusCode(), rejected.body());
    }
    HttpResponse<String> noOp = request("PATCH", path, "{\"schema:name\": \"Patch Content Group\"}",
        authHeaderAdmin, "application/merge-patch+json", etag);
    Assertions.assertEquals(200, noOp.statusCode(), noOp.body());
    Assertions.assertEquals(etag, noOp.headers().firstValue("ETag").orElseThrow());
    HttpResponse<String> removed = request("PATCH", path, "{\"schema:description\": null}",
        authHeaderAdmin, "application/merge-patch+json", etag);
    Assertions.assertEquals(200, removed.statusCode(), removed.body());
    Assertions.assertFalse(JsonMapper.STRICT_MAPPER.readTree(removed.body()).hasNonNull("schema:description"));
  }

  /**
   * Merge-patch reads an explicit null as "remove this property". A group must always have a name, so
   * the request is refused — and refused as a bad request. It used to reach the update, where the null
   * name was lowercased for the NAME_LOWER property and threw, answering 500.
   */
  @Test
  public void patchCanNotRemoveTheGroupName() throws Exception {
    String groupId = createGroup("Patch Null Name Group", "a group whose name will be patched away");

    HttpResponse<String> patched = request("PATCH", "/groups/" + encode(groupId),
        "{\"schema:name\": null}", authHeaderAdmin, "application/merge-patch+json", "\"1\"");
    Assertions.assertEquals(400, patched.statusCode(), "removing the name should be refused: " + patched.body());

    HttpResponse<String> after = request("GET", "/groups/" + encode(groupId), null, authHeaderAdmin);
    Assertions.assertEquals("Patch Null Name Group",
        JsonMapper.STRICT_MAPPER.readTree(after.body()).get("schema:name").asText(),
        "the refused patch must have left the name alone");
  }

  /**
   * A group write accepts the name and the description, and refuses anything else. The Workspace
   * used to PUT the whole group document it had read back — identifier, provenance, source hash and
   * all — and the handler read the two properties it knew and dropped the rest in silence. A
   * misspelled property was answered the same way: 200, with nothing changed.
   */
  @Test
  public void aGroupWriteRefusesPropertiesItDoesNotAccept() throws Exception {
    HttpResponse<String> created = request("POST", "/groups",
        "{\"schema:name\": \"Closed Contract Group\", \"schema:description\": \"a group for the closed body test\","
            + " \"specialGroup\": \"everybody\"}",
        authHeaderAdmin, "application/json", null);
    Assertions.assertEquals(400, created.statusCode(), "POST with an unsupported property: " + created.body());
    Assertions.assertTrue(created.body().contains("specialGroup"), created.body());

    String groupId = createGroup("Closed Contract Group", "a group for the closed body test");
    String path = "/groups/" + encode(groupId);

    HttpResponse<String> read = request("GET", path, null, authHeaderAdmin);
    Assertions.assertEquals(200, read.statusCode(), read.body());
    String etag = read.headers().firstValue("ETag").orElseThrow();

    HttpResponse<String> echoed = request("PUT", path, read.body(), authHeaderAdmin,
        "application/json", etag);
    Assertions.assertEquals(400, echoed.statusCode(), "PUT of the response document: " + echoed.body());
    Assertions.assertTrue(echoed.body().contains("@id"), echoed.body());

    HttpResponse<String> misspelled = request("PATCH", path, "{\"schema:naem\": \"Renamed\"}",
        authHeaderAdmin, "application/merge-patch+json", etag);
    Assertions.assertEquals(400, misspelled.statusCode(), "PATCH with a misspelled property: " + misspelled.body());
    Assertions.assertTrue(misspelled.body().contains("schema:naem"), misspelled.body());

    HttpResponse<String> after = request("GET", path, null, authHeaderAdmin);
    Assertions.assertEquals("Closed Contract Group",
        JsonMapper.STRICT_MAPPER.readTree(after.body()).get("schema:name").asText(),
        "a refused write must leave the group alone");
  }

  /**
   * A rename onto a sibling's name is the same collision {@link #duplicateGroupNameIsRejected} pins on
   * create, and it gets the same answer: 409 with the key, not the 400 the rename path used to give.
   * Asserted on both writing endpoints, which share the check.
   */
  @Test
  public void renamingOntoAnExistingNameIsRejectedAsConflict() throws Exception {
    createGroup("Rename Target Group", "the name that is already taken");
    String otherId = createGroup("Rename Source Group", "the group that will try to take it");

    HttpResponse<String> put = request("PUT", "/groups/" + encode(otherId),
        "{\"schema:name\": \"Rename Target Group\", \"schema:description\": \"still trying\"}",
        authHeaderAdmin, "application/json", "\"1\"");
    Assertions.assertEquals(409, put.statusCode(), "PUT rename collision: " + put.body());
    Assertions.assertTrue(put.body().contains("groupAlreadyPresent"), put.body());

    HttpResponse<String> patch = request("PATCH", "/groups/" + encode(otherId),
        "{\"schema:name\": \"Rename Target Group\"}", authHeaderAdmin,
        "application/merge-patch+json", "\"1\"");
    Assertions.assertEquals(409, patch.statusCode(), "PATCH rename collision: " + patch.body());
    Assertions.assertTrue(patch.body().contains("groupAlreadyPresent"), patch.body());
  }

  /**
   * Group names are unique without regard to case. The uniqueness lookup used to match the cased NAME
   * property, so a name differing only in case passed the check and both groups existed — indexed and
   * listed next to each other by the lowercase name they shared.
   */
  @Test
  public void groupNamesCollideRegardlessOfCase() throws Exception {
    createGroup("Case Sensitivity Group", "the original");

    HttpResponse<String> lowered = request("POST", "/groups",
        "{\"schema:name\": \"case sensitivity group\", \"schema:description\": \"the same name, lowercased\"}",
        authHeaderAdmin);
    Assertions.assertEquals(409, lowered.statusCode(), "a lowercased duplicate should collide: " + lowered.body());
    Assertions.assertTrue(lowered.body().contains("groupAlreadyPresent"), lowered.body());
  }

  /**
   * A merge patch that renames a group keeps the lowercased name in step, which the case-insensitive
   * uniqueness check reads: after the rename, the new name in another case collides and the old one
   * is free again.
   */
  @Test
  public void aPatchRenameKeepsTheCaseInsensitiveNameInStep() throws Exception {
    String suffix = UUID.randomUUID().toString();
    String path = "/groups/" + encode(createGroup("Patch Rename Before " + suffix, "renamed by patch"));

    HttpResponse<String> renamed = request("PATCH", path, "{\"schema:name\": \"Patch Rename After " + suffix + "\"}",
        authHeaderAdmin, "application/merge-patch+json", "\"1\"");
    Assertions.assertEquals(200, renamed.statusCode(), renamed.body());
    Assertions.assertEquals("\"2\"", renamed.headers().firstValue("ETag").orElse(null));
    Assertions.assertEquals("Patch Rename After " + suffix,
        JsonMapper.STRICT_MAPPER.readTree(request("GET", path, null, authHeaderAdmin).body()).get("schema:name").asText());

    HttpResponse<String> taken = request("POST", "/groups",
        "{\"schema:name\": \"patch rename after " + suffix + "\", \"schema:description\": \"lowercased\"}",
        authHeaderAdmin);
    Assertions.assertEquals(409, taken.statusCode(), "the renamed group's name in another case: " + taken.body());
    Assertions.assertTrue(taken.body().contains("groupAlreadyPresent"), taken.body());

    createGroup("PATCH RENAME BEFORE " + suffix, "the old name, free again");
  }

  /** A patch that changes nothing still honours its precondition: a stale tag is refused, not answered 200. */
  @Test
  public void aNoOpPatchWithAStaleTagIsRefused() throws Exception {
    String path = "/groups/" + encode(createGroup("Stale No-op Patch " + UUID.randomUUID(), "unchanged"));
    HttpResponse<String> moved = request("PATCH", path, "{\"schema:description\": \"changed\"}",
        authHeaderAdmin, "application/merge-patch+json", "\"1\"");
    Assertions.assertEquals(200, moved.statusCode(), moved.body());

    HttpResponse<String> stale = request("PATCH", path, "{\"schema:description\": \"changed\"}",
        authHeaderAdmin, "application/merge-patch+json", "\"1\"");
    Assertions.assertEquals(412, stale.statusCode(), stale.body());
    Assertions.assertEquals("\"2\"",
        JsonMapper.STRICT_MAPPER.readTree(stale.body()).path("parameters").path("currentETag").asText(), stale.body());
  }

  /**
   * A membership request naming a user the graph does not hold is refused whole. The relation queries
   * match on id and affect nothing when the node is absent, so the unknown user used to be dropped in
   * silence while the rest of the request was applied and the caller was answered 200.
   */
  @Test
  public void memberUpdateNamingAnUnknownUserChangesNothing() throws Exception {
    String groupId = createGroup("Unknown Member Group", "a group to aim a bad membership at");
    String usersPath = "/groups/" + encode(groupId) + "/users";

    HttpResponse<String> before = request("GET", usersPath, null, authHeaderAdmin);
    Assertions.assertEquals(200, before.statusCode());
    String membershipBefore = before.body();
    String membershipEtag = before.headers().firstValue("ETag").orElseThrow();

    String adminId = JsonMapper.STRICT_MAPPER.readTree(membershipBefore).get("users").get(0).get("user").get("@id").asText();
    String unknownId = "https://metadatacenter.orgx/users/00000000-0000-0000-0000-000000000000";
    HttpResponse<String> updated = request("PUT", usersPath,
        "{\"users\": ["
            + "{\"user\": {\"@id\": \"" + adminId + "\"}, \"administrator\": true, \"member\": true},"
            + "{\"user\": {\"@id\": \"" + unknownId + "\"}, \"administrator\": false, \"member\": true}"
            + "]}",
        authHeaderAdmin, "application/json", membershipEtag);
    Assertions.assertEquals(404, updated.statusCode(), "an unknown user should fail the request: " + updated.body());
    Assertions.assertTrue(updated.body().contains("userNotFound"), updated.body());

    HttpResponse<String> after = request("GET", usersPath, null, authHeaderAdmin);
    Assertions.assertEquals(membershipBefore, after.body(),
        "the refused membership change must have left the group untouched");
  }

  @Test
  public void membershipReplacementRequiresAndAdvancesItsOwnEtag() throws Exception {
    String groupId = createGroup("Membership ETag Group", "a group with versioned membership");
    String usersPath = "/groups/" + encode(groupId) + "/users";

    HttpResponse<String> initial = request("GET", usersPath, null, authHeaderAdmin);
    Assertions.assertEquals(200, initial.statusCode());
    String initialEtag = initial.headers().firstValue("ETag").orElseThrow();
    Assertions.assertEquals("\"1\"", initialEtag);

    // The membership as it stands, restated in the shape a write takes. The listing is wider than
    // the request: a member comes back carrying the user's name and email, and goes in named by
    // identifier alone. This test used to echo the response body back, and was answered only
    // because the request type tolerated the extra properties. It no longer does, so a client that
    // means "leave the membership as it is" has to say so in the request's own shape.
    String unchanged = asMembershipRequest(initial.body());
    HttpResponse<String> missing = request("PUT", usersPath, unchanged, authHeaderAdmin);
    Assertions.assertEquals(428, missing.statusCode(), missing.body());

    HttpResponse<String> updated = request("PUT", usersPath, unchanged, authHeaderAdmin,
        "application/json", initialEtag);
    Assertions.assertEquals(200, updated.statusCode(), updated.body());
    Assertions.assertEquals("\"2\"", updated.headers().firstValue("ETag").orElseThrow());

    HttpResponse<String> stale = request("PUT", usersPath, unchanged, authHeaderAdmin,
        "application/json", initialEtag);
    Assertions.assertEquals(412, stale.statusCode(), stale.body());
    Assertions.assertEquals("\"2\"",
        JsonMapper.STRICT_MAPPER.readTree(stale.body()).get("parameters").get("currentETag").asText());

    HttpResponse<String> wildcard = request("PUT", usersPath, unchanged, authHeaderAdmin,
        "application/json", "*");
    Assertions.assertEquals(200, wildcard.statusCode(), wildcard.body());
    Assertions.assertEquals("\"3\"", wildcard.headers().firstValue("ETag").orElseThrow());
  }

  @Test
  public void everybodyGroupCanNotBeDeleted() throws Exception {
    HttpResponse<String> groups = request("GET", "/groups", null, authHeaderAdmin);
    JsonNode groupList = JsonMapper.STRICT_MAPPER.readTree(groups.body()).get("groups");
    String everybodyId = null;
    for (JsonNode g : groupList) {
      if ("Everybody".equals(g.get("schema:name").asText())) {
        everybodyId = g.get("@id").asText();
      }
    }
    Assertions.assertNotNull(everybodyId, "The Everybody group must exist");

    for (String alias : List.of(everybodyId, everybodyId.substring(everybodyId.lastIndexOf('/') + 1))) {
      HttpResponse<String> deleted = request("DELETE", "/groups/" + encode(alias), null, authHeaderAdmin);
      Assertions.assertEquals(400, deleted.statusCode(), deleted.body());
    }
  }

  @Test
  public void everybodyGroupMembershipCanNotBeReplaced() throws Exception {
    HttpResponse<String> groups = request("GET", "/groups", null, authHeaderAdmin);
    JsonNode groupList = JsonMapper.STRICT_MAPPER.readTree(groups.body()).get("groups");
    String everybodyId = null;
    for (JsonNode group : groupList) {
      if ("Everybody".equals(group.get("schema:name").asText())) {
        everybodyId = group.get("@id").asText();
      }
    }
    Assertions.assertNotNull(everybodyId, "The Everybody group must exist");

    String usersPath = "/groups/" + encode(everybodyId) + "/users";
    HttpResponse<String> before = request("GET", usersPath, null, authHeaderAdmin);
    Assertions.assertEquals(200, before.statusCode(), before.body());

    HttpResponse<String> replaced = request("PUT", usersPath, "{\"users\": []}",
        authHeaderAdmin, "application/json", "*");
    Assertions.assertEquals(400, replaced.statusCode(), replaced.body());

    HttpResponse<String> after = request("GET", usersPath, null, authHeaderAdmin);
    Assertions.assertEquals(200, after.statusCode(), after.body());
    Assertions.assertEquals(before.body(), after.body(),
        "the refused replacement must leave Everybody's membership unchanged");
    Assertions.assertEquals(before.headers().firstValue("ETag"), after.headers().firstValue("ETag"),
        "the refused replacement must not advance Everybody's membership revision");
  }

}
