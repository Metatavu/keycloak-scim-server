package fi.metatavu.keycloak.scim.server.users;

import fi.metatavu.keycloak.scim.server.ScimContext;
import fi.metatavu.keycloak.scim.server.consts.ScimRoles;
import org.keycloak.models.FederatedIdentityModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;

import java.util.Optional;
import java.util.function.Predicate;

/**
 * Decides whether a SCIM create that clashes with an existing user may adopt that user instead of
 * failing with 409.
 *
 * Adoption covers users that an identity provider login created before the SCIM client provisioned
 * them (first-broker-login). Such users lack the scim-managed role, so they are invisible to the
 * SCIM client's matching query, and the client's follow-up create would otherwise fail forever.
 */
public final class ScimUserAdoption {

    private ScimUserAdoption() {
    }

    /**
     * Resolves the users a create request clashes with into the single user to consider for adoption
     *
     * @param byUsername user with the requested username, or null
     * @param byEmail user with the requested email, or null
     * @return the conflicting user, or null when there is no conflict or the username and email
     *     belong to different users
     */
    public static UserModel singleConflict(UserModel byUsername, UserModel byEmail) {
        if (byUsername == null) {
            return byEmail;
        }

        if (byEmail == null || byEmail.getId().equals(byUsername.getId())) {
            return byUsername;
        }

        return null;
    }

    /**
     * Returns the alias of the identity provider link that makes the user adoptable.
     *
     * Fails closed: service accounts, users that SCIM already manages and realms without the
     * scim-managed role never qualify.
     *
     * @param scimContext SCIM context
     * @param user candidate user
     * @param qualifyingAlias predicate selecting the identity provider aliases that qualify
     * @return alias of the qualifying link, or empty when the user may not be adopted
     */
    public static Optional<String> findQualifyingLink(
        ScimContext scimContext,
        UserModel user,
        Predicate<String> qualifyingAlias
    ) {
        if (user.getServiceAccountClientLink() != null) {
            return Optional.empty();
        }

        RoleModel scimManagedRole = scimContext.getRealm().getRole(ScimRoles.SCIM_MANAGED_ROLE);
        if (scimManagedRole == null || user.hasRole(scimManagedRole)) {
            return Optional.empty();
        }

        return scimContext.getSession().users()
            .getFederatedIdentitiesStream(scimContext.getRealm(), user)
            .map(FederatedIdentityModel::getIdentityProvider)
            .filter(qualifyingAlias)
            .findFirst();
    }

    /**
     * Completes an adoption after the create request has been applied to the user: grants the
     * scim-managed role and, like a SCIM create, marks an email supplied by the SCIM client as verified
     *
     * @param realm realm
     * @param user adopted user
     * @param emailProvided whether the create request carried an email
     */
    public static void completeAdoption(RealmModel realm, UserModel user, boolean emailProvided) {
        RoleModel scimManagedRole = realm.getRole(ScimRoles.SCIM_MANAGED_ROLE);
        if (scimManagedRole != null) {
            user.grantRole(scimManagedRole);
        }

        if (emailProvided) {
            user.setEmailVerified(true);
        }
    }
}
