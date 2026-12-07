package fi.metatavu.keycloak.scim.server.test.tests.unit;

import fi.metatavu.keycloak.scim.server.ScimContext;
import fi.metatavu.keycloak.scim.server.consts.ScimRoles;
import fi.metatavu.keycloak.scim.server.model.User;
import fi.metatavu.keycloak.scim.server.model.UserEmailsInner;
import fi.metatavu.keycloak.scim.server.users.ScimUserAdoption;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.keycloak.models.FederatedIdentityModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the decision whether an existing user may be adopted by a SCIM create
 */
@ExtendWith(MockitoExtension.class)
class ScimUserAdoptionTest {

    private static final Predicate<String> ANY_IDP = alias -> true;

    @Mock
    private ScimContext scimContext;

    @Mock
    private KeycloakSession session;

    @Mock
    private UserProvider userProvider;

    @Mock
    private RealmModel realm;

    @Mock
    private RoleModel scimManagedRole;

    @Mock
    private UserModel user;

    @Mock
    private UserModel otherUser;

    @BeforeEach
    void setUp() {
        lenient().when(scimContext.getSession()).thenReturn(session);
        lenient().when(scimContext.getRealm()).thenReturn(realm);
        lenient().when(session.users()).thenReturn(userProvider);
        lenient().when(realm.getRole(ScimRoles.SCIM_MANAGED_ROLE)).thenReturn(scimManagedRole);
        lenient().when(user.getId()).thenReturn("user-1");
        lenient().when(otherUser.getId()).thenReturn("user-2");
    }

    @Test
    void singleConflictIsNullWithoutConflict() {
        assertNull(ScimUserAdoption.singleConflict(null, null));
    }

    @Test
    void singleConflictReturnsUsernameOrEmailMatch() {
        assertSame(user, ScimUserAdoption.singleConflict(user, null));
        assertSame(user, ScimUserAdoption.singleConflict(null, user));
    }

    @Test
    void singleConflictReturnsUserMatchingBoth() {
        assertSame(user, ScimUserAdoption.singleConflict(user, user));
    }

    @Test
    void singleConflictIsNullWhenUsernameAndEmailBelongToDifferentUsers() {
        assertNull(ScimUserAdoption.singleConflict(user, otherUser));
    }

    @Test
    void qualifiesWhenLinkedToQualifyingIdp() {
        linkTo("entra");

        assertEquals(Optional.of("entra"), ScimUserAdoption.findQualifyingLink(scimContext, user, "entra"::equals, request("user")));
    }

    @Test
    void doesNotQualifyWhenLinkedToOtherIdp() {
        linkTo("other");

        assertEquals(Optional.empty(), ScimUserAdoption.findQualifyingLink(scimContext, user, "entra"::equals, request("user")));
    }

    @Test
    void doesNotQualifyWhenLinkIdentifiesSomeoneElse() {
        linkTo("entra");

        assertEquals(Optional.empty(), ScimUserAdoption.findQualifyingLink(scimContext, user, ANY_IDP, request("someone-else")));
    }

    @Test
    void linkMatchesRequestByUsernameIgnoringCase() {
        assertTrue(ScimUserAdoption.linkMatchesRequest(link("sub", "User@Example.com"), request("user@example.com")));
    }

    @Test
    void linkMatchesRequestByEmail() {
        User request = request("jdoe");
        request.addEmailsItem(new UserEmailsInner().value("other@example.com"));
        request.addEmailsItem(new UserEmailsInner().value("JDoe@example.com"));

        assertTrue(ScimUserAdoption.linkMatchesRequest(link("sub", "jdoe@example.com"), request));
    }

    @Test
    void linkMatchesRequestByExternalId() {
        User request = request("jdoe");
        request.putAdditionalProperty("externalId", "sub");

        assertTrue(ScimUserAdoption.linkMatchesRequest(link("sub", "unrelated"), request));
    }

    @Test
    void linkDoesNotMatchUnrelatedRequest() {
        User request = request("bob");
        request.addEmailsItem(new UserEmailsInner().value("bob@example.com"));
        request.putAdditionalProperty("externalId", "bob-object-id");

        assertFalse(ScimUserAdoption.linkMatchesRequest(link("alice-sub", "alice"), request));
    }

    @Test
    void linkWithoutUsernameMatchesOnlyByExternalId() {
        User request = request("bob");

        assertFalse(ScimUserAdoption.linkMatchesRequest(link("sub", null), request));
        assertFalse(ScimUserAdoption.linkMatchesRequest(link("sub", " "), request));

        request.putAdditionalProperty("externalId", " ");
        assertFalse(ScimUserAdoption.linkMatchesRequest(link(" ", null), request));
    }

    @Test
    void doesNotQualifyWithoutIdpLink() {
        when(userProvider.getFederatedIdentitiesStream(realm, user)).thenReturn(Stream.empty());

        assertEquals(Optional.empty(), ScimUserAdoption.findQualifyingLink(scimContext, user, ANY_IDP, request("user")));
    }

    @Test
    void doesNotQualifyWhenAlreadyManaged() {
        when(user.hasRole(scimManagedRole)).thenReturn(true);
        lenient().when(userProvider.getFederatedIdentitiesStream(realm, user))
            .thenReturn(Stream.of(new FederatedIdentityModel("entra", "sub", "user")));

        assertEquals(Optional.empty(), ScimUserAdoption.findQualifyingLink(scimContext, user, ANY_IDP, request("user")));
    }

    @Test
    void doesNotQualifyForServiceAccount() {
        when(user.getServiceAccountClientLink()).thenReturn("client-id");

        assertEquals(Optional.empty(), ScimUserAdoption.findQualifyingLink(scimContext, user, ANY_IDP, request("user")));
        verify(userProvider, never()).getFederatedIdentitiesStream(realm, user);
    }

    @Test
    void doesNotQualifyWhenManagedRoleIsMissing() {
        when(realm.getRole(ScimRoles.SCIM_MANAGED_ROLE)).thenReturn(null);

        assertEquals(Optional.empty(), ScimUserAdoption.findQualifyingLink(scimContext, user, ANY_IDP, request("user")));
    }

    @Test
    void completeAdoptionGrantsRoleAndVerifiesProvidedEmail() {
        ScimUserAdoption.completeAdoption(realm, user, true);

        verify(user).grantRole(scimManagedRole);
        verify(user).setEmailVerified(true);
    }

    @Test
    void completeAdoptionLeavesEmailVerificationAloneWithoutEmail() {
        ScimUserAdoption.completeAdoption(realm, user, false);

        verify(user).grantRole(scimManagedRole);
        verify(user, never()).setEmailVerified(true);
    }

    private static User request(String userName) {
        return new User().userName(userName);
    }

    private static FederatedIdentityModel link(String subject, String userName) {
        return new FederatedIdentityModel("entra", subject, userName);
    }

    private void linkTo(String alias) {
        when(user.hasRole(scimManagedRole)).thenReturn(false);
        when(userProvider.getFederatedIdentitiesStream(realm, user))
            .thenReturn(Stream.of(new FederatedIdentityModel(alias, "sub", "user")));
    }
}
