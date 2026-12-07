package fi.metatavu.keycloak.scim.server.test.tests.functional;

import fi.metatavu.keycloak.scim.server.test.ScimClient;
import fi.metatavu.keycloak.scim.server.test.TestConsts;
import fi.metatavu.keycloak.scim.server.test.client.ApiException;
import fi.metatavu.keycloak.scim.server.test.client.model.Group;
import fi.metatavu.keycloak.scim.server.test.client.model.GroupMembersInner;
import fi.metatavu.keycloak.scim.server.test.client.model.PatchRequest;
import fi.metatavu.keycloak.scim.server.test.client.model.PatchRequestOperationsInner;
import fi.metatavu.keycloak.scim.server.test.client.model.User;
import fi.metatavu.keycloak.scim.server.test.tests.AbstractInternalAuthRealmScimTest;
import fi.metatavu.keycloak.scim.server.test.utils.ScimErrorAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the scim.adopt.federated.users realm setting: a SCIM create that clashes with a user
 * created by an identity provider login adopts that user instead of failing with 409.
 */
@Testcontainers
class RealmAdoptFederatedUsersTestsIT extends AbstractInternalAuthRealmScimTest {

    private static final String ADOPT_FEDERATED_USERS = "scim.adopt.federated.users";
    private static final String IDENTITY_PROVIDER_ALIAS = "scim.identity.provider.alias";
    private static final String EMAIL_AS_USERNAME = "scim.email.as.username";
    private static final String TEST_IDP = "keycloak-oidc";

    @AfterEach
    void resetSettings() {
        setRealmAttribute(TestConsts.TEST_REALM, ADOPT_FEDERATED_USERS, null);
        setRealmAttribute(TestConsts.TEST_REALM, IDENTITY_PROVIDER_ALIAS, null);
        setRealmAttribute(TestConsts.TEST_REALM, EMAIL_AS_USERNAME, null);
    }

    @Test
    void testAdoptsIdpLinkedUser() throws ApiException {
        ScimClient scimClient = getAuthenticatedScimClient();
        String userId = createIdpUser("adopt-me");
        Group group = createGroup(scimClient, "adopt-group");

        try {
            enableAdoption();

            User request = createUserRequest("adopt-me", "adopt-me@example.com");
            request.setName(getName("Adopted", "User"));
            request.putAdditionalProperty("externalId", "entra-object-id-1");

            User adopted = scimClient.createUser(request);

            assertEquals(userId, adopted.getId());
            assertEquals("Adopted", adopted.getName().getGivenName());

            UserRepresentation realmUser = findRealmUser(TestConsts.TEST_REALM, userId);
            assertEquals(List.of("entra-object-id-1"), realmUser.getAttributes().get("externalId"));
            assertTrue(getUserRealmRoleMappings(TestConsts.TEST_REALM, userId).stream()
                .map(RoleRepresentation::getName)
                .anyMatch("scim-managed"::equals));

            // The adopted user is now a regular SCIM user: visible, patchable and assignable to groups
            assertEquals(userId, scimClient.listUsers("userName eq \"adopt-me\"", 0, 10).getResources().getFirst().getId());
            assertEquals(204, scimClient.patchGroup(group.getId(), addMembersPatch(userId)).status());
            assertEquals(List.of(userId), scimClient.findGroup(group.getId()).getMembers().stream()
                .map(GroupMembersInner::getValue)
                .toList());
        } finally {
            deleteRealmGroup(TestConsts.TEST_REALM, group.getId());
            deleteRealmUser(TestConsts.TEST_REALM, userId);
        }
    }

    @Test
    void testAdoptedUserGetsVerifiedEmail() throws ApiException {
        ScimClient scimClient = getAuthenticatedScimClient();
        String userId = createIdpUser("adopt-verified");

        try {
            enableAdoption();

            scimClient.createUser(createUserRequest("adopt-verified", "adopt-verified@example.com"));

            assertTrue(findRealmUser(TestConsts.TEST_REALM, userId).isEmailVerified());
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, userId);
        }
    }

    @Test
    void testEmailOnlyMatchWithDifferentUsernameFailsValidationWithoutGrantingRole() {
        ScimClient scimClient = getAuthenticatedScimClient();
        String userId = createIdpUser("adopt-email-only");

        try {
            enableAdoption();

            // The link's subject identifies the requested user, so the account qualifies for adoption
            User request = createUserRequest("adopt-email-only-upn", "adopt-email-only@example.com");
            request.putAdditionalProperty("externalId", "adopt-email-only-subject");

            // The test realm does not allow editing usernames, so adopting under another username is rejected
            ApiException exception = assertThrows(ApiException.class, () -> scimClient.createUser(request));
            assertEquals(400, exception.getCode());
            assertNoScimManagedRole(userId);
            assertEquals("adopt-email-only", findRealmUser(TestConsts.TEST_REALM, userId).getUsername());
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, userId);
        }
    }

    @Test
    void testConflictWhenLinkIdentifiesAnotherPerson() {
        ScimClient scimClient = getAuthenticatedScimClient();
        // An account whose owner signed in through the trusted provider as someone else, and which
        // now holds the username and email of the user being provisioned
        String userId = createRealmUser(TestConsts.TEST_REALM, "adopt-squatted", "Idp", "User");
        linkFederatedIdentity(TestConsts.TEST_REALM, userId, TEST_IDP, "adopt-squatter");

        try {
            enableAdoption();

            User request = createUserRequest("adopt-squatted", "adopt-squatted@example.com");
            request.putAdditionalProperty("externalId", "adopt-squatted-object-id");

            ApiException exception = assertThrows(ApiException.class, () -> scimClient.createUser(request));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
            assertNoScimManagedRole(userId);
            assertNull(findRealmUser(TestConsts.TEST_REALM, userId).getAttributes());
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, userId);
        }
    }

    @Test
    void testConflictWhenOnlyEmailMatchesAndLinkIdentifiesAnotherPerson() {
        ScimClient scimClient = getAuthenticatedScimClient();
        String userId = createIdpUser("adopt-email-squatter");

        try {
            enableAdoption();

            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("adopt-email-victim", "adopt-email-squatter@example.com")));
            ScimErrorAssertions.assertScimError(exception, 409, "email");
            assertNoScimManagedRole(userId);
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, userId);
        }
    }

    @Test
    void testUserNameAsEmailIsNotAdoptedInRealmMode() {
        ScimClient scimClient = getAuthenticatedScimClient();
        String userId = createIdpUser("adopt-realm-eau");

        try {
            enableAdoption();
            setRealmAttribute(TestConsts.TEST_REALM, EMAIL_AS_USERNAME, "true");

            // Only organization creates take the email from the userName. In realm mode the request is
            // neither matched to the user holding that email nor reported as a conflict; it is left to
            // user profile validation, which rejects it as it did before adoption existed.
            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("adopt-realm-eau@example.com")));
            assertEquals(400, exception.getCode());
            assertNoScimManagedRole(userId);
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, userId);
        }
    }

    @Test
    void testConflictWhenDisabled() {
        ScimClient scimClient = getAuthenticatedScimClient();
        String userId = createIdpUser("adopt-disabled");

        try {
            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("adopt-disabled")));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
            assertNoScimManagedRole(userId);
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, userId);
        }
    }

    @Test
    void testConflictForUserWithoutIdpLink() {
        ScimClient scimClient = getAuthenticatedScimClient();
        String userId = createRealmUser(TestConsts.TEST_REALM, "adopt-local", "Local", "User");

        try {
            enableAdoption();

            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("adopt-local")));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
            assertNoScimManagedRole(userId);
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, userId);
        }
    }

    @Test
    void testConflictWhenUsernameAndEmailBelongToDifferentUsers() {
        ScimClient scimClient = getAuthenticatedScimClient();
        String firstUserId = createIdpUser("adopt-split-a");
        String secondUserId = createIdpUser("adopt-split-b");

        try {
            enableAdoption();

            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("adopt-split-a", "adopt-split-b@example.com")));
            assertEquals(409, exception.getCode());
            assertNoScimManagedRole(firstUserId);
            assertNoScimManagedRole(secondUserId);
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, firstUserId);
            deleteRealmUser(TestConsts.TEST_REALM, secondUserId);
        }
    }

    @Test
    void testConflictForAlreadyManagedUser() throws ApiException {
        ScimClient scimClient = getAuthenticatedScimClient();
        User created = createUser(scimClient, "adopt-managed", "Managed", "User");

        try {
            linkFederatedIdentity(TestConsts.TEST_REALM, created.getId(), TEST_IDP, "adopt-managed");
            enableAdoption();

            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("adopt-managed")));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, created.getId());
        }
    }

    @Test
    void testConflictWhenLinkedToOtherIdpThanConfiguredAlias() {
        ScimClient scimClient = getAuthenticatedScimClient();
        String userId = createIdpUser("adopt-other-idp");

        try {
            setRealmAttribute(TestConsts.TEST_REALM, ADOPT_FEDERATED_USERS, "true");
            setRealmAttribute(TestConsts.TEST_REALM, IDENTITY_PROVIDER_ALIAS, "some-other-idp");

            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("adopt-other-idp")));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
            assertNoScimManagedRole(userId);
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, userId);
        }
    }

    @Test
    void testConflictWhenNoIdentityProviderAliasIsConfigured() {
        ScimClient scimClient = getAuthenticatedScimClient();
        String userId = createIdpUser("adopt-no-alias");

        try {
            setRealmAttribute(TestConsts.TEST_REALM, ADOPT_FEDERATED_USERS, "true");
            // The test container sets SCIM_IDENTITY_PROVIDER_ALIAS; a blank realm attribute overrides it
            setRealmAttribute(TestConsts.TEST_REALM, IDENTITY_PROVIDER_ALIAS, " ");

            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("adopt-no-alias")));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
            assertNoScimManagedRole(userId);
        } finally {
            deleteRealmUser(TestConsts.TEST_REALM, userId);
        }
    }

    /**
     * Enables adoption and trusts the test identity provider
     */
    private void enableAdoption() {
        setRealmAttribute(TestConsts.TEST_REALM, ADOPT_FEDERATED_USERS, "true");
        setRealmAttribute(TestConsts.TEST_REALM, IDENTITY_PROVIDER_ALIAS, TEST_IDP);
    }

    /**
     * Creates a realm user linked to the test identity provider, like a first-broker-login would
     */
    private String createIdpUser(String username) {
        String userId = createRealmUser(TestConsts.TEST_REALM, username, "Idp", "User");
        linkFederatedIdentity(TestConsts.TEST_REALM, userId, TEST_IDP, username);
        return userId;
    }

    private void assertNoScimManagedRole(String userId) {
        assertTrue(getUserRealmRoleMappings(TestConsts.TEST_REALM, userId).stream()
            .map(RoleRepresentation::getName)
            .noneMatch("scim-managed"::equals));
    }

    private PatchRequest addMembersPatch(String userId) {
        GroupMembersInner member = new GroupMembersInner();
        member.setValue(userId);
        PatchRequestOperationsInner operation = new PatchRequestOperationsInner();
        operation.setOp("add");
        operation.setPath("members");
        operation.setValue(List.of(member));
        PatchRequest request = new PatchRequest();
        request.setSchemas(List.of("urn:ietf:params:scim:api:messages:2.0:PatchOp"));
        request.setOperations(List.of(operation));
        return request;
    }
}
