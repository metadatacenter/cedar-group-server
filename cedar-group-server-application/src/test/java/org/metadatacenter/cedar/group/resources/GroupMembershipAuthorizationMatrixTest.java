package org.metadatacenter.cedar.group.resources;

import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.group.GroupServerApplication;
import org.metadatacenter.cedar.group.GroupServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.security.model.auth.CedarGroupUserRequest;
import org.metadatacenter.server.security.model.auth.CedarGroupUsersRequest;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.PermissionMatrix;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.metadatacenter.util.test.PermissionMatrix.Actor.ADMIN;
import static org.metadatacenter.util.test.PermissionMatrix.Actor.ANONYMOUS;
import static org.metadatacenter.util.test.PermissionMatrix.Actor.OTHER_USER;
import static org.metadatacenter.util.test.PermissionMatrix.Actor.OWNER;

/**
 * Who may change a group's membership — asked of a member, not only of a stranger.
 *
 * <p>{@link GroupsAuthorizationMatrixTest} covers the stranger: someone with no relationship to the
 * group is refused every write. The untested actor is the plain member, and it is the one that
 * matters, because group membership is the widest lever in the sharing model. A grant to a group
 * applies to whoever is in it at the time of asking, so whoever can edit the membership can hand out
 * access to every resource ever shared with that group — without touching those resources' ACLs and
 * without their owners being involved. Whether that power stops at the administrators is therefore a
 * security boundary, and it was unasserted.
 *
 * <p>The endpoint gates on {@code userAdministersGroup(gid) || <system permission>} and answers
 * Forbidden, so the expectation is that a member is refused exactly as a stranger is. The
 * administrator's own success is asserted alongside, because a table of refusals cannot show whether
 * the endpoint discriminates or is simply broken for everyone.
 *
 * <p>The request body is serialized from the real {@link CedarGroupUsersRequest} rather than written
 * by hand, and it restates the membership unchanged so that the administrator's row is idempotent and
 * cannot disturb the rows around it. Both properties matter: a body the endpoint rejects as malformed
 * would be answered 400 before authority was considered, and every row would then pass while
 * asserting nothing about who may change a membership.
 */
@Tag("integration")
public class GroupMembershipAuthorizationMatrixTest {

  static {
    // Must run before the test support boots the server, which reads the Neo4j env vars. Ports are
    // assigned by the OS, so they cannot collide with the dev server or the other test in this module.
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_GROUP_HTTP_PORT", "0",
        "CEDAR_GROUP_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1"));
  }

  public static final DropwizardTestSupport<GroupServerConfiguration> SERVER =
      new DropwizardTestSupport<>(GroupServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  private static Map<PermissionMatrix.Actor, String> actors;
  private static String groupPath;
  private static String groupUsersPath;
  private static String unchangedMembershipBody;
  private static String changedMembershipBody;
  private static CedarUser plainMember;
  private static CedarUser groupCreator;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_GROUP);
    CedarConfig cedarConfig = CedarConfig.getInstance(environment);
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    EmbeddedCedarNeo4j.seed(cedarConfig);

    String adminHeader = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);
    actors = Map.of(
        OWNER, TestAuthUtil.getTestUser1AuthHeader(cedarConfig),
        OTHER_USER, TestAuthUtil.getTestUser2AuthHeader(cedarConfig),
        ADMIN, adminHeader);

    CedarUser adminUser = TestAuthUtil.getAdminUser(cedarConfig);
    CedarUser user2 = TestAuthUtil.getTestUser2(cedarConfig);
    plainMember = user2;
    groupCreator = TestAuthUtil.getTestUser1(cedarConfig);

    // The admin creates and administers the fixture group so OWNER and OTHER_USER do not administer it.
    HttpResponse<String> created = send("POST", "/groups",
        "{\"schema:name\": \"Membership Matrix Group\", \"schema:description\": \"membership matrix fixture\"}",
        adminHeader);
    Assertions.assertEquals(201, created.statusCode(), "fixture group was not created: " + created.body());
    String groupId = created.body().replaceAll("(?s).*\"@id\"\\s*:\\s*\"([^\"]+)\".*", "$1");
    Assertions.assertTrue(groupId.startsWith("http"), "could not read the fixture group id from: " + created.body());
    String encoded = URLEncoder.encode(groupId, StandardCharsets.UTF_8);
    groupPath = "/groups/" + encoded;
    groupUsersPath = groupPath + "/users";

    // The membership under test: the admin administers, test user 2 is a plain member. Sent as the
    // body of every row below as well, so the administrator's row asks for no change.
    CedarGroupUsersRequest membership = new CedarGroupUsersRequest();
    membership.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(adminUser.getId()), true, true));
    membership.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(user2.getId()), false, true));
    unchangedMembershipBody = JsonMapper.STRICT_MAPPER.writeValueAsString(membership);

    // What a refused caller asks for: the member made an administrator and the stranger added. A
    // refused request that landed anyway would show in the roster.
    CedarGroupUsersRequest changed = new CedarGroupUsersRequest();
    changed.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(adminUser.getId()), true, true));
    changed.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(user2.getId()), true, true));
    changed.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(groupCreator.getId()), false, true));
    changedMembershipBody = JsonMapper.STRICT_MAPPER.writeValueAsString(changed);

    HttpResponse<String> seeded = send("PUT", groupUsersPath, unchangedMembershipBody, adminHeader, "*");
    Assertions.assertEquals(200, seeded.statusCode(),
        "the fixture membership was not established: " + seeded.body());
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
  }

  @Test
  public void onlyAnAdministratorMayChangeTheMembership() throws Exception {
    HttpResponse<String> before = send("GET", groupUsersPath, null, actors.get(ADMIN));
    Assertions.assertEquals(200, before.statusCode(), before.body());
    PermissionMatrix matrix = new PermissionMatrix("http://localhost:" + SERVER.getLocalPort(), actors);

    // The boundary. OTHER_USER is a member of this group, so this row is the one the existing matrix
    // could not ask: being in the group must not carry the power to decide who else is. Each refused
    // caller asks for a change, so a refusal that wrote it would show in the roster.
    matrix.when("PUT", groupUsersPath, changedMembershipBody)
        .header("If-Match", "*")
        .expect(ANONYMOUS, 401)
        .expect(OTHER_USER, 403)   // a member, and refused
        .expect(OWNER, 403);       // neither member nor administrator

    // Reads, and this is the row the class exists for. OTHER_USER is a member of this group and is
    // still refused its roster: reading who else is in a group requires administering it, not
    // belonging to it. That distinction is not fussiness. Every account belongs to the everybody
    // group, so a rule admitting members would hand the deployment's entire user directory, email
    // addresses included, to anyone with a login. A member being refused here is what proves the
    // rule is the one that closes that, and GroupsAuthorizationMatrixTest asserts the everybody
    // roster directly.
    //
    // The group's own record stays readable, so a member can still see the group they belong to and
    // any account can choose it as the target of a share.
    //
    // Pinned to the single code rather than accepting "200 or 403". An expectation that accepts either
    // asserts almost nothing, and that is not hypothetical: the re-share row in
    // FolderPermissionLevelMatrixTest looked like a passing denial until its single expected code
    // forced the question, at which point it turned out to be an escalation.
    matrix.when("GET", groupUsersPath)
        .expect(ANONYMOUS, 401)
        .expect(ADMIN, 200)
        .expect(OTHER_USER, 403);

    matrix.when("GET", groupPath)
        .expect(ANONYMOUS, 401)
        .expect(ADMIN, 200)
        .expect(OTHER_USER, 200);

    matrix.verify();

    // The refusals must have changed nothing: the same roster at the same revision. Read as the
    // administrator, who is definitely allowed to look.
    HttpResponse<String> after = send("GET", groupUsersPath, null, actors.get(ADMIN));
    Assertions.assertEquals(200, after.statusCode(), "the administrator should be able to read the membership");
    Assertions.assertEquals(before.body(), after.body(), "a refused membership change altered the roster");
    Assertions.assertEquals(before.headers().firstValue("ETag"), after.headers().firstValue("ETag"),
        "a refused membership change advanced the roster's revision");

    // The administrator administers the group, so the same write is allowed; the body changes nothing.
    HttpResponse<String> allowed = send("PUT", groupUsersPath, unchangedMembershipBody, actors.get(ADMIN), "*");
    Assertions.assertEquals(200, allowed.statusCode(), allowed.body());
  }

  @Test
  public void callerMembershipIsPrivateFreshAndIndependentOfSystemPermissions() throws Exception {
    String selfPath = groupPath + "/membership/me";
    assertCallerMembership(selfPath, actors.get(OWNER), false, false);
    assertCallerMembership(selfPath, actors.get(OTHER_USER), true, false);
    assertCallerMembership(selfPath, actors.get(ADMIN), true, true);
    Assertions.assertEquals(401, send("GET", selfPath, null, null).statusCode());
    Assertions.assertEquals(404, send("GET", "/groups/" +
        URLEncoder.encode("https://example.org/groups/missing", StandardCharsets.UTF_8) + "/membership/me",
        null, actors.get(OWNER)).statusCode());

    // The built-in administrator can manage this new group without belonging to it.
    HttpResponse<String> created = send("POST", "/groups",
        "{\"schema:name\":\"Caller membership lifecycle\",\"schema:description\":\"\"}", actors.get(OWNER));
    Assertions.assertEquals(201, created.statusCode(), created.body());
    String path = "/groups/" + URLEncoder.encode(
        JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText(), StandardCharsets.UTF_8);
    try {
      assertCallerMembership(path + "/membership/me", actors.get(ADMIN), false, false);
      // Neither supplying someone else's ID nor reading one's own status unlocks their roster.
      assertCallerMembership(path + "/membership/me?userId=" +
          URLEncoder.encode(groupCreator.getId(), StandardCharsets.UTF_8), actors.get(OTHER_USER), false, false);
      for (boolean[] flags : new boolean[][]{{true, false}, {false, true}, {true, false}, {false, false}}) {
        CedarGroupUsersRequest membership = new CedarGroupUsersRequest();
        membership.getUsers().add(new CedarGroupUserRequest(
            new ResourcePermissionUser(groupCreator.getId()), true, true));
        if (flags[0] || flags[1]) membership.getUsers().add(new CedarGroupUserRequest(
            new ResourcePermissionUser(plainMember.getId()), flags[1], flags[0]));
        HttpResponse<String> changed = send("PUT", path + "/users",
            JsonMapper.STRICT_MAPPER.writeValueAsString(membership), actors.get(OWNER), "*");
        Assertions.assertEquals(200, changed.statusCode(), changed.body());
        assertCallerMembership(path + "/membership/me", actors.get(OTHER_USER), flags[0], flags[1]);
        assertOwnGroup(path, actors.get(OTHER_USER), flags[0], flags[1]);
        Assertions.assertEquals(flags[1] ? 200 : 403,
            send("GET", path + "/users", null, actors.get(OTHER_USER)).statusCode());
      }
    } finally {
      Assertions.assertEquals(204, send("DELETE", path, null, actors.get(OWNER), "*").statusCode());
    }
    Assertions.assertEquals(404, send("GET", path + "/membership/me", null, actors.get(OWNER)).statusCode());

    var listing = JsonMapper.STRICT_MAPPER.readTree(send("GET", "/groups", null, actors.get(OWNER)).body());
    var everyone = java.util.stream.StreamSupport.stream(listing.get("groups").spliterator(), false)
        .filter(g -> "EVERYBODY".equals(g.path("specialGroup").asText())).findFirst().orElseThrow();
    String everyonePath = "/groups/" + URLEncoder.encode(everyone.get("@id").asText(), StandardCharsets.UTF_8);
    assertCallerMembership(everyonePath + "/membership/me", actors.get(OTHER_USER), true, false);
    Assertions.assertEquals(403, send("GET", everyonePath + "/users", null, actors.get(OTHER_USER)).statusCode());
  }

  @Test
  public void aMemberSeesWhoRunsTheGroupAndLeavesIt() throws Exception {
    HttpResponse<String> created = send("POST", "/groups",
        "{\"schema:name\":\"Group to leave\",\"schema:description\":\"\"}", actors.get(OWNER));
    Assertions.assertEquals(201, created.statusCode(), created.body());
    String path = "/groups/" + URLEncoder.encode(
        JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText(), StandardCharsets.UTF_8);
    String member = actors.get(OTHER_USER);
    try {
      // Outside the group: no names, and nothing to leave.
      Assertions.assertEquals(401, send("GET", path + "/administrators", null, null).statusCode());
      Assertions.assertEquals(403, send("GET", path + "/administrators", null, member).statusCode());
      Assertions.assertEquals(401, send("DELETE", path + "/membership/me", null, null).statusCode());
      Assertions.assertEquals(204, send("DELETE", path + "/membership/me", null, member).statusCode());

      CedarGroupUsersRequest membership = new CedarGroupUsersRequest();
      membership.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(groupCreator.getId()), true, true));
      membership.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(plainMember.getId()), false, true));
      String withMember = JsonMapper.STRICT_MAPPER.writeValueAsString(membership);
      HttpResponse<String> joined = send("PUT", path + "/users", withMember, actors.get(OWNER), "*");
      Assertions.assertEquals(200, joined.statusCode(), joined.body());
      String joinedRevision = joined.headers().firstValue("ETag").orElseThrow();

      for (String actor : new String[]{member, actors.get(OWNER), actors.get(ADMIN)}) {
        HttpResponse<String> names = send("GET", path + "/administrators", null, actor);
        Assertions.assertEquals(200, names.statusCode(), names.body());
        Assertions.assertEquals("private, no-store", names.headers().firstValue("Cache-Control").orElseThrow());
        // Exact payload equality proves that no identifier, email address or other member escapes.
        Assertions.assertEquals(JsonMapper.STRICT_MAPPER.valueToTree(Map.of("administrators", java.util.List.of(
            Map.of("firstName", groupCreator.getFirstName(), "lastName", groupCreator.getLastName())))),
            JsonMapper.STRICT_MAPPER.readTree(names.body()));
      }

      HttpResponse<String> refused = send("DELETE", path + "/membership/me", null, actors.get(OWNER));
      Assertions.assertEquals(409, refused.statusCode(), refused.body());
      Assertions.assertTrue(refused.body().contains("groupUsersNotUpdated"), refused.body());

      Assertions.assertEquals(204, send("DELETE", path + "/membership/me", null, member).statusCode());
      assertCallerMembership(path + "/membership/me", member, false, false);
      assertCallerMembership(path + "/membership/me", actors.get(OWNER), true, true);
      Assertions.assertEquals(403, send("GET", path + "/administrators", null, member).statusCode());
      // The administrator's page still holds the roster from before, which must not put them back.
      Assertions.assertEquals(412,
          send("PUT", path + "/users", withMember, actors.get(OWNER), joinedRevision).statusCode());
      assertCallerMembership(path + "/membership/me", member, false, false);
    } finally {
      Assertions.assertEquals(204, send("DELETE", path, null, actors.get(OWNER), "*").statusCode());
    }
    Assertions.assertEquals(404, send("GET", path + "/administrators", null, member).statusCode());
    Assertions.assertEquals(404, send("DELETE", path + "/membership/me", null, member).statusCode());

    var listing = JsonMapper.STRICT_MAPPER.readTree(send("GET", "/groups", null, member).body());
    var everyone = java.util.stream.StreamSupport.stream(listing.get("groups").spliterator(), false)
        .filter(g -> "EVERYBODY".equals(g.path("specialGroup").asText())).findFirst().orElseThrow();
    String everyonePath = "/groups/" + URLEncoder.encode(everyone.get("@id").asText(), StandardCharsets.UTF_8);
    Assertions.assertEquals(400, send("DELETE", everyonePath + "/membership/me", null, member).statusCode());
    assertCallerMembership(everyonePath + "/membership/me", member, true, false);
    Assertions.assertEquals(403, send("GET", everyonePath + "/administrators", null, member).statusCode());
  }

  /** The caller's list holds the group at `path` with these relationships, or leaves it out when there are none. */
  private static void assertOwnGroup(String path, String actor, boolean member, boolean administrator)
      throws Exception {
    Assertions.assertEquals(401, send("GET", "/groups/membership/me", null, null).statusCode());
    HttpResponse<String> response = send("GET", "/groups/membership/me", null, actor);
    Assertions.assertEquals(200, response.statusCode(), response.body());
    Assertions.assertEquals("private, no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    String id = java.net.URLDecoder.decode(path.substring("/groups/".length()), StandardCharsets.UTF_8);
    var own = java.util.stream.StreamSupport.stream(
            JsonMapper.STRICT_MAPPER.readTree(response.body()).get("groups").spliterator(), false)
        .filter(group -> id.equals(group.path("@id").asText())).toList();
    // Exact payload equality proves that no names, email addresses, roster or count escape.
    Assertions.assertEquals(member || administrator
        ? java.util.List.of(JsonMapper.STRICT_MAPPER.valueToTree(
            Map.of("@id", id, "member", member, "administrator", administrator)))
        : java.util.List.of(), own);
  }

  private static void assertCallerMembership(String path, String actor, boolean member, boolean administrator)
      throws Exception {
    HttpResponse<String> response = send("GET", path, null, actor);
    Assertions.assertEquals(200, response.statusCode(), response.body());
    // Exact payload equality proves that no IDs, names, email addresses, roster or count escape.
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.valueToTree(Map.of(
        "member", member, "administrator", administrator)), JsonMapper.STRICT_MAPPER.readTree(response.body()));
    Assertions.assertEquals("private, no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    Assertions.assertTrue(response.headers().firstValue("ETag").isEmpty());
  }

  @Test
  public void aMembershipReplacementMustKeepAnAdministrator() throws Exception {
    CedarGroupUsersRequest withoutAdministrator = new CedarGroupUsersRequest();
    withoutAdministrator.getUsers().add(
        new CedarGroupUserRequest(new ResourcePermissionUser(plainMember.getId()), false, true));

    HttpResponse<String> before = send("GET", groupUsersPath, null, actors.get(ADMIN));
    HttpResponse<String> rejected = send("PUT", groupUsersPath,
        JsonMapper.STRICT_MAPPER.writeValueAsString(withoutAdministrator), actors.get(ADMIN), "*");

    Assertions.assertEquals(400, rejected.statusCode(), rejected.body());
    Assertions.assertTrue(rejected.body().contains("groupRequiresAdministrator"), rejected.body());

    HttpResponse<String> after = send("GET", groupUsersPath, null, actors.get(ADMIN));
    Assertions.assertEquals(200, after.statusCode());
    Assertions.assertEquals(before.body(), after.body(), "a rejected replacement must leave the membership unchanged");
    Assertions.assertEquals(before.headers().firstValue("ETag"), after.headers().firstValue("ETag"),
        "a rejected replacement must not advance the membership's revision");
  }

  private static HttpResponse<String> send(String method, String path, String body, String authHeader)
      throws Exception {
    return send(method, path, body, authHeader, null);
  }

  private static HttpResponse<String> send(String method, String path, String body, String authHeader,
                                           String ifMatch) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Content-Type", "application/json");
    if (authHeader != null) {
      builder.header("Authorization", authHeader);
    }
    if (ifMatch != null) {
      builder.header("If-Match", ifMatch);
    }
    builder.method(method, body == null
        ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body));
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

}
