package fi.metatavu.keycloak.scim.server.test.tests.functional;

import fi.metatavu.keycloak.scim.server.test.ScimClient;
import fi.metatavu.keycloak.scim.server.test.TestConsts;
import fi.metatavu.keycloak.scim.server.test.client.ApiException;
import fi.metatavu.keycloak.scim.server.test.client.model.User;
import fi.metatavu.keycloak.scim.server.test.tests.AbstractOrganizationScimTest;
import fi.metatavu.keycloak.scim.server.test.utils.ScimErrorAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the SCIM_ADOPT_FEDERATED_USERS organization setting: a SCIM create that clashes with
 * an organization member created by an organization identity provider login adopts that member
 * instead of failing with 409.
 */
@Testcontainers
class OrganizationAdoptFederatedUsersTestsIT extends AbstractOrganizationScimTest {

    private static final String ADOPT_FEDERATED_USERS = "SCIM_ADOPT_FEDERATED_USERS";

    /** Identity provider of organization 1 in kc-organizations.json */
    private static final String ORGANIZATION_1_IDP = "external-org1";

    /** Identity provider of another organization in kc-organizations.json */
    private static final String OTHER_ORGANIZATION_IDP = "external-emailasusernameorg";

    @AfterEach
    void resetSettings() {
        setOrganizationAttribute(TestConsts.ORGANIZATIONS_REALM, TestConsts.ORGANIZATION_1_ID, ADOPT_FEDERATED_USERS, null);
        setOrganizationAttribute(TestConsts.ORGANIZATIONS_REALM, TestConsts.ORGANIZATION_EMAIL_AS_USERNAME_ID, ADOPT_FEDERATED_USERS, null);
    }

    @Test
    void testAdoptsIdpLinkedMember() throws ApiException, IOException {
        ScimClient scimClient = getAuthenticatedScimClient(TestConsts.ORGANIZATION_1_ID);
        String userId = createIdpMember("org-adopt-me", ORGANIZATION_1_IDP);

        try {
            enableAdoption();
            clearAdminEvents();

            User request = createUserRequest("org-adopt-me", "org-adopt-me@example.com");
            request.setName(getName("Adopted", "Member"));
            request.putAdditionalProperty("externalId", "entra-object-id-2");

            User adopted = scimClient.createUser(request);

            assertEquals(userId, adopted.getId());

            UserRepresentation realmUser = findRealmUser(TestConsts.ORGANIZATIONS_REALM, userId);
            assertEquals(List.of("entra-object-id-2"), realmUser.getAttributes().get("externalId"));
            assertTrue(hasScimManagedRole(userId));
            assertEquals("Adopted", scimClient.findUser(userId).getName().getGivenName());

            // Adoption updates an existing account, so it reports an update and no create
            List<AdminEvent> adminEvents = getAdminEvents();
            assertEquals(1, adminEvents.size());
            assertUserAdminEvent(
                adminEvents.getFirst(),
                TestConsts.ORGANIZATIONS_REALM,
                TestConsts.ORGANIZATIONS_REALM_ID,
                userId,
                OperationType.UPDATE
            );
        } finally {
            deleteRealmUser(TestConsts.ORGANIZATIONS_REALM, userId);
        }
    }

    @Test
    void testAdoptsMemberByEmailWhenEmailIsUsedAsUsername() throws ApiException {
        ScimClient scimClient = getAuthenticatedScimClient(TestConsts.ORGANIZATION_EMAIL_AS_USERNAME_ID);
        String email = "org-adopt-upn@example.com";
        // The login created the account under another Keycloak username than the email SCIM sends as userName
        String userId = createOrganizationMember(TestConsts.ORGANIZATIONS_REALM, TestConsts.ORGANIZATION_EMAIL_AS_USERNAME_ID, newUser("org-adopt-upn"));
        linkFederatedIdentity(TestConsts.ORGANIZATIONS_REALM, userId, OTHER_ORGANIZATION_IDP, email);

        try {
            setOrganizationAttribute(TestConsts.ORGANIZATIONS_REALM, TestConsts.ORGANIZATION_EMAIL_AS_USERNAME_ID, ADOPT_FEDERATED_USERS, "true");

            // No emails array: the userName is the only place the email appears
            User adopted = scimClient.createUser(createUserRequest(email));

            assertEquals(userId, adopted.getId());
            assertEquals(email, adopted.getUserName());
            assertTrue(hasScimManagedRole(userId));
            assertEquals("org-adopt-upn", findRealmUser(TestConsts.ORGANIZATIONS_REALM, userId).getUsername());
            // Like a normal create in this mode, which takes the email from the userName and verifies it
            assertTrue(findRealmUser(TestConsts.ORGANIZATIONS_REALM, userId).isEmailVerified());
        } finally {
            deleteRealmUser(TestConsts.ORGANIZATIONS_REALM, userId);
        }
    }

    @Test
    void testEmailOnlyMatchWithDifferentUsernameFailsValidationWithoutGrantingRole() throws ApiException {
        ScimClient scimClient = getAuthenticatedScimClient(TestConsts.ORGANIZATION_1_ID);
        String userId = createIdpMember("org-adopt-by-email", ORGANIZATION_1_IDP);

        try {
            enableAdoption();

            // The organizations realm does not allow editing usernames, so adopting under another username is rejected
            User request = createUserRequest("org-adopt-by-email-upn", "org-adopt-by-email@example.com");
            request.putAdditionalProperty("externalId", "org-adopt-by-email-subject");

            ApiException exception = assertThrows(ApiException.class, () -> scimClient.createUser(request));
            assertEquals(400, exception.getCode());
            assertFalse(hasScimManagedRole(userId));
            assertEquals("org-adopt-by-email", findRealmUser(TestConsts.ORGANIZATIONS_REALM, userId).getUsername());
        } finally {
            deleteRealmUser(TestConsts.ORGANIZATIONS_REALM, userId);
        }
    }

    @Test
    void testConflictWhenLinkIdentifiesAnotherPerson() {
        ScimClient scimClient = getAuthenticatedScimClient(TestConsts.ORGANIZATION_1_ID);
        String userId = createOrganizationMember(TestConsts.ORGANIZATIONS_REALM, TestConsts.ORGANIZATION_1_ID, newUser("org-adopt-squatted"));
        linkFederatedIdentity(TestConsts.ORGANIZATIONS_REALM, userId, ORGANIZATION_1_IDP, "org-adopt-squatter");

        try {
            enableAdoption();

            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("org-adopt-squatted", "org-adopt-squatted@example.com")));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
            assertFalse(hasScimManagedRole(userId));
        } finally {
            deleteRealmUser(TestConsts.ORGANIZATIONS_REALM, userId);
        }
    }

    @Test
    void testConflictWhenUserNameIsTakenAsEmailAndEmailIsUsedAsUsername() {
        ScimClient scimClient = getAuthenticatedScimClient(TestConsts.ORGANIZATION_EMAIL_AS_USERNAME_ID);
        String userId = createOrganizationMember(TestConsts.ORGANIZATIONS_REALM, TestConsts.ORGANIZATION_EMAIL_AS_USERNAME_ID, newUser("org-adopt-taken"));

        try {
            // Adoption is off: the userName is the email the create would store, so it must clash
            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("org-adopt-taken@example.com")));
            ScimErrorAssertions.assertScimError(exception, 409, "email");
            assertFalse(hasScimManagedRole(userId));
        } finally {
            deleteRealmUser(TestConsts.ORGANIZATIONS_REALM, userId);
        }
    }

    @Test
    void testConflictWhenDisabled() {
        ScimClient scimClient = getAuthenticatedScimClient(TestConsts.ORGANIZATION_1_ID);
        String userId = createIdpMember("org-adopt-disabled", ORGANIZATION_1_IDP);

        try {
            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("org-adopt-disabled")));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
            assertFalse(hasScimManagedRole(userId));
        } finally {
            deleteRealmUser(TestConsts.ORGANIZATIONS_REALM, userId);
        }
    }

    @Test
    void testConflictForMemberWithoutIdpLink() {
        ScimClient scimClient = getAuthenticatedScimClient(TestConsts.ORGANIZATION_1_ID);
        String userId = createOrganizationMember(TestConsts.ORGANIZATIONS_REALM, TestConsts.ORGANIZATION_1_ID, newUser("org-adopt-local"));

        try {
            enableAdoption();

            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("org-adopt-local")));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
            assertFalse(hasScimManagedRole(userId));
        } finally {
            deleteRealmUser(TestConsts.ORGANIZATIONS_REALM, userId);
        }
    }

    @Test
    void testConflictForMemberLinkedToOtherOrganizationsIdp() {
        ScimClient scimClient = getAuthenticatedScimClient(TestConsts.ORGANIZATION_1_ID);
        String userId = createIdpMember("org-adopt-foreign-idp", OTHER_ORGANIZATION_IDP);

        try {
            enableAdoption();

            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("org-adopt-foreign-idp")));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
            assertFalse(hasScimManagedRole(userId));
        } finally {
            deleteRealmUser(TestConsts.ORGANIZATIONS_REALM, userId);
        }
    }

    @Test
    void testConflictForIdpLinkedUserOutsideOrganization() {
        ScimClient scimClient = getAuthenticatedScimClient(TestConsts.ORGANIZATION_1_ID);
        String userId = createRealmUser(TestConsts.ORGANIZATIONS_REALM, newUser("org-adopt-non-member"));
        linkFederatedIdentity(TestConsts.ORGANIZATIONS_REALM, userId, ORGANIZATION_1_IDP, "org-adopt-non-member");

        try {
            enableAdoption();

            ApiException exception = assertThrows(ApiException.class,
                () -> scimClient.createUser(createUserRequest("org-adopt-non-member")));
            ScimErrorAssertions.assertScimError(exception, 409, "username");
            assertFalse(hasScimManagedRole(userId));
        } finally {
            deleteRealmUser(TestConsts.ORGANIZATIONS_REALM, userId);
        }
    }

    private void enableAdoption() {
        setOrganizationAttribute(TestConsts.ORGANIZATIONS_REALM, TestConsts.ORGANIZATION_1_ID, ADOPT_FEDERATED_USERS, "true");
    }

    /**
     * Creates an organization 1 member linked to the given identity provider, like an organization
     * identity provider login would
     */
    private String createIdpMember(String username, String identityProviderAlias) {
        String userId = createOrganizationMember(TestConsts.ORGANIZATIONS_REALM, TestConsts.ORGANIZATION_1_ID, newUser(username));
        linkFederatedIdentity(TestConsts.ORGANIZATIONS_REALM, userId, identityProviderAlias, username);
        return userId;
    }

    private UserRepresentation newUser(String username) {
        UserRepresentation newUser = new UserRepresentation();
        newUser.setUsername(username);
        newUser.setFirstName("Idp");
        newUser.setLastName("Member");
        newUser.setEmail(String.format("%s@example.com", username));
        newUser.setEnabled(true);
        return newUser;
    }

    private boolean hasScimManagedRole(String userId) {
        return getUserRealmRoleMappings(TestConsts.ORGANIZATIONS_REALM, userId).stream()
            .map(RoleRepresentation::getName)
            .anyMatch("scim-managed"::equals);
    }
}
