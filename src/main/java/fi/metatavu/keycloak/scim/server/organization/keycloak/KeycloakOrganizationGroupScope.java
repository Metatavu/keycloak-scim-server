package fi.metatavu.keycloak.scim.server.organization.keycloak;

import fi.metatavu.keycloak.scim.server.groups.GroupScope;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.OrganizationModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.organization.OrganizationProvider;

import java.util.Objects;
import java.util.stream.Stream;

/**
 * The top-level groups of one Keycloak organization. SCIM has no group hierarchy, so it creates, lists and
 * finds only these; subgroups created in the admin console stay out of reach.
 *
 * <p>Top-level organization groups are the children of an internal group in which Keycloak keeps every
 * organization member. That internal group is not top-level itself, so SCIM cannot reach it either.
 */
class KeycloakOrganizationGroupScope implements GroupScope {

    private final KeycloakSession session;
    private final RealmModel realm;
    private final OrganizationModel organization;

    KeycloakOrganizationGroupScope(KeycloakSession session, RealmModel realm, OrganizationModel organization) {
        this.session = session;
        this.realm = realm;
        this.organization = organization;
    }

    @Override
    public GroupModel createGroup(String displayName) {
        return getOrganizationProvider().createGroup(organization, displayName, null);
    }

    @Override
    public GroupModel findGroup(String groupId) {
        GroupModel group = session.groups().getGroupById(realm, groupId);
        return group != null && isTopLevelGroup(group) ? group : null;
    }

    @Override
    public Stream<GroupModel> getGroupsStream() {
        return getOrganizationProvider().getTopLevelGroups(organization, null, null);
    }

    @Override
    public Stream<GroupModel> getGroupsByNameStream(String displayName) {
        String internalGroupId = getInternalGroupId();
        return getOrganizationProvider().searchGroupsByName(organization, displayName, true, null, null)
            .filter(group -> Objects.equals(group.getParentId(), internalGroupId));
    }

    @Override
    public boolean canBeMember(UserModel user) {
        return getOrganizationProvider().isMember(organization, user);
    }

    @Override
    public ResourceType getGroupResourceType() {
        return ResourceType.ORGANIZATION_GROUP;
    }

    @Override
    public ResourceType getGroupMembershipResourceType() {
        return ResourceType.ORGANIZATION_GROUP_MEMBERSHIP;
    }

    @Override
    public String getGroupResourcePath(GroupModel group) {
        return "organizations/" + organization.getId() + "/groups/" + group.getId();
    }

    private boolean isTopLevelGroup(GroupModel group) {
        return group.getType() == GroupModel.Type.ORGANIZATION
            && group.getOrganization() != null
            && Objects.equals(group.getOrganization().getId(), organization.getId())
            && Objects.equals(group.getParentId(), getInternalGroupId());
    }

    private String getInternalGroupId() {
        return getOrganizationProvider().getOrganizationGroup(organization).getId();
    }

    private OrganizationProvider getOrganizationProvider() {
        return session.getProvider(OrganizationProvider.class);
    }

}
