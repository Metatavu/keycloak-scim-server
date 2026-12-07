package fi.metatavu.keycloak.scim.server.test.tests;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dasniko.testcontainers.keycloak.KeycloakContainer;
import fi.metatavu.keycloak.scim.server.test.ScimClient;
import fi.metatavu.keycloak.scim.server.test.client.ApiException;
import fi.metatavu.keycloak.scim.server.test.client.model.Group;
import fi.metatavu.keycloak.scim.server.test.client.model.User;
import fi.metatavu.keycloak.scim.server.test.client.model.UserEmailsInner;
import fi.metatavu.keycloak.scim.server.test.client.model.UserName;
import fi.metatavu.keycloak.scim.server.test.utils.KeycloakTestUtils;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import org.junit.jupiter.api.AfterEach;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.representations.idm.FederatedIdentityRepresentation;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.MemberRepresentation;
import org.keycloak.admin.client.resource.OrganizationResource;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.OrganizationRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.keycloak.util.JsonSerialization;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.Network;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Abstract base class for SCIM tests
 */
public abstract class AbstractScimTest {

    protected static final Network network = Network.newNetwork();

    @AfterEach
    void clearAdminEventsAfter() throws IOException, InterruptedException {
        clearAdminEvents();
    }

    /**
     * Returns the Keycloak container
     *
     * @return Keycloak container
     */
    protected abstract KeycloakContainer getKeycloakContainer();

    /**
     * Finds user from the test realm
     *
     * @param userId user ID
     * @return user representation
     */
    protected UserRepresentation findRealmUser(String realm, String userId) {
        return getKeycloakContainer().getKeycloakAdminClient()
            .realms()
            .realm(realm)
            .users()
            .get(userId)
            .toRepresentation();
    }

    /**
     * Creates a user with the given parameters
     *
     * @param scimClient SCIM client
     * @param userName username
     * @param firstName first name
     * @param lastName last name
     * @return created user
     * @throws ApiException if an error occurs during user creation
     */
    protected User createUser(
        ScimClient scimClient,
        String userName,
        String firstName,
        String lastName
    ) throws ApiException {
        User user = new User();
        user.setUserName(userName);
        user.setActive(true);
        user.setSchemas(List.of("urn:ietf:params:scim:schemas:core:2.0:User"));
        user.setName(getName(firstName, lastName));
        user.setEmails(getEmails(String.format("%s@example.com", userName)));
        User created = scimClient.createUser(user);
        assertNotNull(created);
        return created;
    }

    /**
     * Creates a minimal SCIM user request.
     *
     * @param userName username
     * @return user request
     */
    protected User createUserRequest(String userName) {
        User user = new User();
        user.setUserName(userName);
        user.setActive(true);
        user.setSchemas(List.of("urn:ietf:params:scim:schemas:core:2.0:User"));
        return user;
    }

    /**
     * Creates a minimal SCIM user request with an email.
     *
     * @param userName username
     * @param email email address
     * @return user request
     */
    protected User createUserRequest(String userName, String email) {
        User user = createUserRequest(userName);
        user.setEmails(getEmails(email));
        return user;
    }

    /**
     * Asserts that creating a duplicate username returns a conflict.
     *
     * @param scimClient SCIM client
     * @param realm realm name
     * @param userName duplicate username
     * @throws ApiException if setup creation fails
     */
    protected void assertDuplicateUserCreateConflict(
        ScimClient scimClient,
        String realm,
        String userName
    ) throws ApiException {
        User user = createUserRequest(userName);
        User created = scimClient.createUser(user);
        assertNotNull(created);

        try {
            ApiException exception = assertThrows(ApiException.class, () -> scimClient.createUser(user));
            assertConflictMessage(exception, "username", userName);
        } finally {
            deleteRealmUser(realm, created.getId());
        }
    }

    /**
     * Asserts that creating a duplicate email returns a conflict.
     *
     * @param scimClient SCIM client
     * @param realm realm name
     * @param firstUserName first username
     * @param secondUserName second username
     * @param email duplicate email
     * @throws ApiException if setup creation fails
     */
    protected void assertDuplicateEmailCreateConflict(
        ScimClient scimClient,
        String realm,
        String firstUserName,
        String secondUserName,
        String email
    ) throws ApiException {
        User created = scimClient.createUser(createUserRequest(firstUserName, email));
        assertNotNull(created);

        try {
            User second = createUserRequest(secondUserName, email);
            ApiException exception = assertThrows(ApiException.class, () -> scimClient.createUser(second));
            assertConflictMessage(exception, "email", email);
        } finally {
            deleteRealmUser(realm, created.getId());
        }
    }

    private void assertConflictMessage(ApiException exception, String field, String value) {
        assertEquals(409, exception.getCode());
        assertTrue(exception.getMessage().contains(field),
            String.format("Expected conflict message to mention '%s'; got: %s", field, exception.getMessage()));
        assertTrue(exception.getMessage().contains(value),
            String.format("Expected conflict message to include '%s'; got: %s", value, exception.getMessage()));
    }

    /**
     * Creates multiple users with the given parameters
     *
     * @param scimClient SCIM client
     * @param userName username
     * @param firstName first name
     * @param lastName last name
     * @param count number of users to create
     * @return list of created users
     * @throws ApiException if an error occurs during user creation
     */
    @SuppressWarnings("SameParameterValue")
    protected List<User> createUsers(
        ScimClient scimClient,
        String userName,
        String firstName,
        String lastName,
        int count
    ) throws ApiException {
        List<User> users = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            users.add(createUser(scimClient, String.format("%s-%d", userName, i), String.format("%s-%d", firstName, i), String.format("%s-%d", lastName, i)));
        }

        return users;
    }

    /**
     * Finds organization member
     *
     * @param realm realm name
     * @param organizationId organization ID
     * @param userId user ID
     * @return user representation
     */
    @SuppressWarnings("SameParameterValue")
    protected MemberRepresentation findOrganizationMember(String realm, String organizationId, String userId) {
        return getKeycloakContainer().getKeycloakAdminClient()
            .realms()
            .realm(realm)
            .organizations()
            .get(organizationId)
            .members()
            .member(userId)
            .toRepresentation();
    }

    /**
     * Grants a realm role to a user through the admin API.
     *
     * The admin API ignores realmRoles when creating a user, so roles have to be granted separately.
     *
     * @param realm realm name
     * @param userId user ID
     * @param roleName realm role name
     */
    protected void grantRealmRole(String realm, String userId, String roleName) {
        RealmResource realmResource = getKeycloakContainer().getKeycloakAdminClient().realm(realm);
        RoleRepresentation role = realmResource.roles().get(roleName).toRepresentation();
        realmResource.users().get(userId).roles().realmLevel().add(List.of(role));
    }

    /**
     * Lists user realm role mappings
     *
     * @param userId user ID
     * @return user realm role mappings
     */
    protected List<RoleRepresentation> getUserRealmRoleMappings(String realm, String userId) {
        return getKeycloakContainer().getKeycloakAdminClient()
            .realms()
            .realm(realm)
            .users()
            .get(userId)
            .roles()
            .getAll()
            .getRealmMappings();
    }

    /**
     * Lists user realm role mappings
     *
     * @param userId user ID
     * @return user realm role mappings
     */
    protected List<FederatedIdentityRepresentation> getUserFederatedIdentityLink(String realm, String userId) {
        return getKeycloakContainer().getKeycloakAdminClient()
                .realms()
                .realm(realm)
                .users()
                .get(userId)
                .getFederatedIdentity();
    }

    /**
     * Links a user to an identity provider through the admin API, the way a first-broker-login
     * would, so the user looks like an account created by an identity provider login.
     *
     * @param realm realm name
     * @param userId user ID
     * @param identityProviderAlias identity provider alias
     * @param username username at the identity provider
     */
    protected void linkFederatedIdentity(String realm, String userId, String identityProviderAlias, String username) {
        FederatedIdentityRepresentation link = new FederatedIdentityRepresentation();
        link.setIdentityProvider(identityProviderAlias);
        link.setUserId(String.format("%s-subject", username));
        link.setUserName(username);

        try (Response response = getKeycloakContainer().getKeycloakAdminClient()
                .realm(realm)
                .users()
                .get(userId)
                .addFederatedIdentity(identityProviderAlias, link)) {
            assertEquals(204, response.getStatus());
        }
    }

    /**
     * Creates a user directly through the Keycloak admin API, bypassing SCIM.
     * The created user does not get the scim-managed role.
     *
     * @param realm realm name
     * @param newUser user representation
     * @return created user ID
     */
    protected String createRealmUser(String realm, UserRepresentation newUser) {
        try (Response response = getKeycloakContainer()
                .getKeycloakAdminClient()
                .realm(realm)
                .users()
                .create(newUser)) {
            assertEquals(201, response.getStatus());

            String location = response.getHeaderString("Location");
            return location.substring(location.lastIndexOf("/") + 1);
        }
    }

    /**
     * Creates an enabled user directly through the Keycloak admin API, bypassing SCIM.
     *
     * @param realm realm name
     * @param username username
     * @param firstName first name
     * @param lastName last name
     * @return created user ID
     */
    protected String createRealmUser(String realm, String username, String firstName, String lastName) {
        UserRepresentation newUser = new UserRepresentation();
        newUser.setUsername(username);
        newUser.setFirstName(firstName);
        newUser.setLastName(lastName);
        newUser.setEmail(String.format("%s@example.com", username));
        newUser.setEnabled(true);
        return createRealmUser(realm, newUser);
    }

    /**
     * Sets (or removes, when value is null) a realm attribute through the admin API
     *
     * @param realm realm name
     * @param key attribute key
     * @param value attribute value or null to remove
     */
    protected void setRealmAttribute(String realm, String key, String value) {
        RealmResource realmResource = getKeycloakContainer().getKeycloakAdminClient().realm(realm);
        RealmRepresentation representation = realmResource.toRepresentation();
        Map<String, String> attributes = new HashMap<>(Optional.ofNullable(representation.getAttributes()).orElse(Map.of()));
        if (value == null) {
            attributes.remove(key);
        } else {
            attributes.put(key, value);
        }
        representation.setAttributes(attributes);
        realmResource.update(representation);
    }

    /**
     * Sets (or removes, when value is null) an organization attribute through the admin API
     *
     * @param realm realm name
     * @param organizationId organization ID
     * @param key attribute key
     * @param value attribute value or null to remove
     */
    protected void setOrganizationAttribute(String realm, String organizationId, String key, String value) {
        OrganizationResource organizationResource = getKeycloakContainer().getKeycloakAdminClient()
            .realm(realm)
            .organizations()
            .get(organizationId);
        OrganizationRepresentation representation = organizationResource.toRepresentation();
        Map<String, List<String>> attributes = new HashMap<>(Optional.ofNullable(representation.getAttributes()).orElse(Map.of()));
        if (value == null) {
            attributes.remove(key);
        } else {
            attributes.put(key, List.of(value));
        }
        representation.setAttributes(attributes);
        try (Response response = organizationResource.update(representation)) {
            assertEquals(204, response.getStatus());
        }
    }

    /**
     * Creates a new organization member in Keycloak
     *
     * @param realm realm name
     * @param organizationId organization ID
     * @param newUser new user representation to create
     * @return user ID of the created user
     */
    @SuppressWarnings("SameParameterValue")
    protected String createOrganizationMember(
            String realm,
            String organizationId,
            UserRepresentation newUser
    ) {
        String userId = createRealmUser(realm, newUser);

        try (Response response = getKeycloakContainer()
                .getKeycloakAdminClient()
                .realm(realm)
                .organizations()
                .get(organizationId)
                .members()
                .addMember(userId)) {
            assertEquals(201, response.getStatus());
        }

        return userId;
    }

    /**
     * Deletes user from Keycloak
     *
     * @param userId user ID
     */
    protected void deleteRealmUser(String realm, String userId) {
        getKeycloakContainer().getKeycloakAdminClient()
            .realms()
            .realm(realm)
            .users()
            .get(userId)
            .remove();
    }

    /**
     * Deletes user from Keycloak, ignoring the case where it is already gone
     *
     * @param realm realm name
     * @param userId user ID
     */
    protected void deleteRealmUserIfExists(String realm, String userId) {
        try {
            deleteRealmUser(realm, userId);
        } catch (jakarta.ws.rs.NotFoundException ignored) {
            // already deleted
        }
    }

    /**
     * Deletes users from Keycloak
     *
     * @param users users to delete
     */
    @SuppressWarnings("SameParameterValue")
    protected void deleteRealmUsers(String realm, List<User> users) {
        for (User user : users) {
            deleteRealmUser(realm, user.getId());
        }
    }

    /**
     * Creates a group with the given parameters
     *
     * @param scimClient SCIM client
     * @param displayName display name
     * @return created group
     * @throws ApiException if an error occurs during group creation
     */
    protected Group createGroup(
        ScimClient scimClient,
        String displayName
    ) throws ApiException {
        Group group = new Group();
        group.setDisplayName(displayName);
        group.setSchemas(List.of("urn:ietf:params:scim:schemas:core:2.0:Group"));
        Group created = scimClient.createGroup(group);
        assertNotNull(created);
        return created;
    }

    /**
     * Finds group from Keycloak
     *
     * @param realm realm name
     * @param groupId group ID
     * @return group representation
     */
    protected GroupRepresentation findRealmGroup(String realm, String groupId) {
        return getKeycloakContainer().getKeycloakAdminClient()
            .realms()
            .realm(realm)
            .groups()
            .group(groupId)
            .toRepresentation();
    }

    /**
     * Adds a user to a group directly through the Keycloak admin API, bypassing SCIM
     *
     * @param realm realm name
     * @param userId user ID
     * @param groupId group ID
     */
    protected void addRealmUserToGroup(String realm, String userId, String groupId) {
        getKeycloakContainer().getKeycloakAdminClient()
            .realms()
            .realm(realm)
            .users()
            .get(userId)
            .joinGroup(groupId);
    }

    /**
     * Returns the IDs of all members of a group as seen by the Keycloak admin API,
     * including users that the SCIM API does not expose
     *
     * @param realm realm name
     * @param groupId group ID
     * @return member user IDs
     */
    protected Set<String> getRealmGroupMemberIds(String realm, String groupId) {
        List<UserRepresentation> members = getKeycloakContainer().getKeycloakAdminClient()
            .realms()
            .realm(realm)
            .groups()
            .group(groupId)
            .members();
        Set<String> result = new HashSet<>();
        members.forEach(member -> result.add(member.getId()));
        return result;
    }

    /**
     * Deletes group from Keycloak
     *
     * @param realm realm name
     * @param groupId group ID
     */
    protected void deleteRealmGroup(String realm, String groupId) {
        getKeycloakContainer().getKeycloakAdminClient()
            .realms()
            .realm(realm)
            .groups()
            .group(groupId)
            .remove();
    }

    /**
     * Asserts that two users are equal
     *
     * @param expected expected user
     * @param actual actual user
     */
    protected void assertUserEquals(User expected, User actual) {
        assertEquals(expected.getId(), actual.getId());
        assertEquals(expected.getUserName(), actual.getUserName());
        assertEquals(expected.getName() != null ? expected.getName().getGivenName() : null, actual.getName() != null ? actual.getName().getGivenName() : null);
        assertEquals(expected.getName() != null ? expected.getName().getFamilyName() : null, actual.getName() != null ? actual.getName().getFamilyName() : null);
        assertEquals(expected.getEmails() != null && !expected.getEmails().isEmpty() ? expected.getEmails().getFirst().getValue() : null, actual.getEmails() != null && !actual.getEmails().isEmpty() ? actual.getEmails().getFirst().getValue() : null);
        assertEquals(expected.getAdditionalProperties(), actual.getAdditionalProperties());

        if (expected.getAdditionalProperties() != null) {
            expected.getAdditionalProperties().forEach((key, value) -> assertEquals(value, actual.getAdditionalProperty(key)));
        }
    }

    /**
     * Asserts user
     *
     * @param user user
     * @param expectedId expected ID
     * @param expectedUserName expected username
     * @param expectedGivenName expected given name
     * @param expectedFamilyName expected family name
     * @param expectedEmail expected email
     */
    protected void assertUser(
        User user,
        String expectedId,
        String expectedUserName,
        String expectedGivenName,
        String expectedFamilyName,
        String expectedEmail,
        String expectedExternalId,
        String expectedPreferredLanguage,
        String expectedDisplayName
    ) {
        assertNotNull(user.getId());
        assertNotNull(user.getName());
        assertNotNull(user.getEmails());

        assertEquals(expectedId, user.getId());
        assertEquals(expectedUserName, user.getUserName());
        assertEquals(expectedGivenName, user.getName().getGivenName());
        assertEquals(expectedFamilyName, user.getName().getFamilyName());
        assertEquals(1, user.getEmails().size());
        assertEquals(expectedEmail, user.getEmails().getFirst().getValue());

        assertEquals(expectedExternalId, user.getAdditionalProperty("externalId"));
        assertEquals(expectedPreferredLanguage, user.getAdditionalProperty("preferredLanguage"));
        assertEquals(expectedDisplayName, user.getAdditionalProperty("displayName"));
    }

    /**
     * Creates a UserName object for SCIM user
     *
     * @param givenName given name
     * @param familyName family name
     * @return UserName object
     */
    @SuppressWarnings("SameParameterValue")
    protected UserName getName(
            String givenName,
            String familyName
    ) {
        UserName result = new UserName();
        result.setGivenName(givenName);
        result.setFamilyName(familyName);
        return result;
    }

    /**
     * Returns a list of email addresses for SCIM user
     *
     * @param value email address
     * @return list of email addresses
     */
    @SuppressWarnings("SameParameterValue")
    protected List<UserEmailsInner> getEmails(String value) {
        UserEmailsInner result = new UserEmailsInner();
        result.setValue(value);
        return Collections.singletonList(result);
    }

    /**
     * Starts compliance tests in the compliance tester container
     *
     * @param complianceServerUrl compliance tester URL
     * @param accessToken access token
     * @return run ID
     * @throws IOException when the response body can't be read
     * @throws InterruptedException when the HTTP request is interrupted
     */
    @SuppressWarnings("SameParameterValue")
    protected String startComplianceTests(
        URI complianceServerUrl,
        URI endPointUrl,
        String accessToken,
        boolean usersCheck,
        boolean groupsCheck
    ) throws IOException, InterruptedException {
        URI runUri = UriBuilder.fromUri(complianceServerUrl)
            .path("/test/run")
            .queryParam("endPoint", endPointUrl)
            .queryParam("jwtToken", accessToken)
            .queryParam("usersCheck", usersCheck ? 1 : 0)
            .queryParam("groupsCheck", groupsCheck ? 1 : 0)
            .queryParam("checkIndResLocation", 1)
            .build();

        ObjectMapper objectMapper = new ObjectMapper();

        HttpRequest request = HttpRequest.newBuilder()
            .uri(runUri)
            .POST(HttpRequest.BodyPublishers.noBody())
            .header("Accept", "application/json")
            .build();

        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode responseJson = objectMapper.readTree(response.body());
            return responseJson.get("id").asText();
        }
    }

    /**
     * Fetches compliance test status from the compliance tester container
     *
     * @param complianceServerUrl compliance tester URL
     * @param runId run ID
     * @return compliance test status
     * @throws IOException when the response body can't be read
     * @throws InterruptedException when the HTTP request is interrupted
     */
    protected ComplianceStatus getComplianceStatus(URI complianceServerUrl, String runId) throws IOException, InterruptedException {
        URI statusUri = UriBuilder.fromUri(complianceServerUrl)
                .path("/test/status")
                .queryParam("runId", runId)
                .build();

        ObjectMapper objectMapper = new ObjectMapper();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(statusUri)
                .GET()
                .header("Accept", "application/json")
                .build();

        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            String responseBody = response.body();
            try {
                return objectMapper.readValue(responseBody, ComplianceStatus.class);
            } catch (IOException e) {
                throw new RuntimeException("Failed to parse compliance status response: " + responseBody, e);
            }
        }
    }

    /**
     * Returns admin events that have been recorded during the test execution
     *
     * @return list of admin events
     */
    protected List<AdminEvent> getAdminEvents() throws IOException {
        Path testData = Files.createTempDirectory("testdata");

        try {
            String containerDir = "/tmp/testdata/admin-events";
            Container.ExecResult result = getKeycloakContainer().execInContainer("sh", "-c", "ls " + containerDir + "/*.json");
            if (result.getExitCode() != 0) {
                throw new RuntimeException("Failed to list files: " + result.getStderr());
            }

            String[] containerFiles = result.getStdout().split("\n");

            for (String containerFile : containerFiles) {
                String fileName = containerFile.substring(containerFile.lastIndexOf("/") + 1);
                Path destPath = testData.resolve(fileName);
                getKeycloakContainer().copyFileFromContainer(containerFile, destPath.toString());
            }

            File[] files = testData.toFile().listFiles();
            assertNotNull(files, "Admin events directory is empty or not accessible");


            ObjectMapper adminEventMapper = new ObjectMapper()
                    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

            return Arrays.stream(files)
                .map(file -> {
                    try (FileInputStream fileInputStream = new FileInputStream(file)) {
                        return adminEventMapper.readValue(fileInputStream, AdminEvent.class);
                    } catch (IOException e) {
                        throw new RuntimeException("Failed to read admin event from file: " + file.getAbsolutePath(), e);
                    }
                })
                .toList();
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Clears admin events recorded during the test execution
     */
    protected void clearAdminEvents() throws IOException {
        try {
            getKeycloakContainer().execInContainer(
                "sh", "-c",
                "rm -rf /tmp/testdata/admin-events"
            );
        } catch (Exception e) {
            throw new IOException("Failed to clear admin events", e);
        }
    }

    /**
     * Asserts that the given user admin event matches the expected values
     *
     * @param userEvent the user admin event to assert
     * @param realmName the name of the realm
     * @param realmId the ID of the realm
     * @param userId the ID of the user
     * @param operationType the operation type of the event
     * @throws IOException if there is an error reading the user representation
     */
    @SuppressWarnings("SameParameterValue")
    protected void assertUserAdminEvent(
            AdminEvent userEvent,
            String realmName,
            String realmId,
            String userId,
            OperationType operationType
    ) throws IOException {
        assertNotNull(userEvent);
        assertEquals(realmId, userEvent.getRealmId());
        assertEquals(realmName, userEvent.getRealmName());
        assertEquals(ResourceType.USER, userEvent.getResourceType());
        assertEquals(operationType, userEvent.getOperationType());
        assertEquals("users/" + userId, userEvent.getResourcePath());
        assertEquals("USER", userEvent.getResourceTypeAsString());

        if (operationType != OperationType.DELETE) {
            UserRepresentation realmUser = findRealmUser(realmName, userId);

            UserRepresentation eventUser = JsonSerialization.readValue(userEvent.getRepresentation(), UserRepresentation.class);
            assertNotNull(eventUser);

            assertEquals(realmUser.getId(), eventUser.getId());
            assertEquals(realmUser.getUsername(), eventUser.getUsername());
            assertEquals(realmUser.getFirstName(), eventUser.getFirstName());
            assertEquals(realmUser.getLastName(), eventUser.getLastName());
            assertEquals(realmUser.getEmail(), eventUser.getEmail());
            assertEquals(realmUser.isEnabled(), eventUser.isEnabled());

            if (realmUser.getAttributes() == null) {
                assertNull(eventUser.getAttributes());
            } else {
                assertNotNull(eventUser.getAttributes());
                realmUser.getAttributes().forEach((key, values) -> {
                    assertEquals(values, eventUser.getAttributes().get(key));
                });
            }
        }
    }

    /**
     * Asserts that the given group admin event matches the expected values
     *
     * @param groupEvent the group admin event to assert
     * @param realmName the name of the realm
     * @param realmId the ID of the realm
     * @param groupId the ID of the group
     * @param operationType the operation type of the event
     * @throws IOException if there is an error reading the group representation
     */
    @SuppressWarnings("SameParameterValue")
    protected void assertGroupAdminEvent(
            AdminEvent groupEvent,
            String realmName,
            String realmId,
            String groupId,
            OperationType operationType
    ) throws IOException {
        assertNotNull(groupEvent);
        assertEquals(realmId, groupEvent.getRealmId());
        assertEquals(realmName, groupEvent.getRealmName());
        assertEquals(ResourceType.GROUP, groupEvent.getResourceType());
        assertEquals(operationType, groupEvent.getOperationType());
        assertEquals("groups/" + groupId, groupEvent.getResourcePath());
        assertEquals("GROUP", groupEvent.getResourceTypeAsString());

        if (operationType != OperationType.DELETE) {
            GroupRepresentation realmGroup = findRealmGroup(realmName, groupId);

            GroupRepresentation eventGroup = JsonSerialization.readValue(groupEvent.getRepresentation(), GroupRepresentation.class);
            assertNotNull(eventGroup);

            assertEquals(realmGroup.getId(), eventGroup.getId());
            assertEquals(realmGroup.getName(), eventGroup.getName());
            assertEquals(realmGroup.getPath(), eventGroup.getPath());
        }
    }

    /**
     * Asserts that the given group membership admin event matches the expected values
     *
     * @param membershipEvent the group membership admin event to assert
     * @param realmName the name of the realm
     * @param realmId the ID of the realm
     * @param groupId the ID of the group
     * @param userId the ID of the user
     * @param operationType the operation type of the event (CREATE for join, DELETE for leave)
     * @throws IOException if there is an error reading the event representation
     */
    @SuppressWarnings("SameParameterValue")
    protected void assertGroupMembershipAdminEvent(
            AdminEvent membershipEvent,
            String realmName,
            String realmId,
            String groupId,
            String userId,
            OperationType operationType
    ) throws IOException {
        assertNotNull(membershipEvent);
        assertEquals(realmId, membershipEvent.getRealmId());
        assertEquals(realmName, membershipEvent.getRealmName());
        assertEquals(ResourceType.GROUP_MEMBERSHIP, membershipEvent.getResourceType());
        assertEquals(operationType, membershipEvent.getOperationType());
        assertEquals("groups/" + groupId + "/members/" + userId, membershipEvent.getResourcePath());
        assertEquals("GROUP_MEMBERSHIP", membershipEvent.getResourceTypeAsString());

        // Verify the event contains user details
        assertNotNull(membershipEvent.getDetails());
        assertTrue(membershipEvent.getDetails().containsKey("username"));
    }

    @SuppressWarnings("unused")
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ComplianceStatus {
        public List<ComplianceTestStatus> data;
        public int nextIndex;
    }

    @SuppressWarnings("unused")
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ComplianceTestStatus {
        public boolean success;
        public boolean notSupported;
        public String title;
        public String requestBody;
        public String requestMethod;
        public String responseBody;
        public int responseCode;
        public Map<String, String[]> responseHeaders;
    }
}
