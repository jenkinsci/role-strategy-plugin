import type { SidEntry } from "./assignment.ts";
import type { PermissionGroup } from "./permission.ts";
import type { Role } from "./role.ts";
import type { PermissionTemplate } from "./template.ts";

export interface TemplatesBootstrap {
  templates: PermissionTemplate[];
  permissionGroups: PermissionGroup[];
  canEdit: boolean;
}

export interface RoleTypeBootstrap {
  /** Whether the current user may see this role type at all. */
  visible: boolean;
  canEdit: boolean;
  permissionGroups: PermissionGroup[];
  roles: Role[];
}

export interface ManageRolesBootstrap {
  globalRoles: RoleTypeBootstrap;
  projectRoles: RoleTypeBootstrap;
  slaveRoles: RoleTypeBootstrap;
  /** All permission templates, for the item-role dialog's template selector. */
  templates: PermissionTemplate[];
  /**
   * Full name of the folder when the page manages the roles of a folder. Roles
   * created there must be scoped to this folder or to folders inside it.
   */
  folderScope?: string;
  /**
   * With {@link folderScope}: the permissions the current user may grant,
   * those they hold on the folder.
   */
  grantablePermissionIds?: string[];
}

export interface AssignRoleTypeBootstrap {
  /** Whether the current user may see this role type at all. */
  visible: boolean;
  canEdit: boolean;
  roles: Role[];
  entries: SidEntry[];
  /** For the role permissions tooltip, mirroring Manage Roles' permission catalogue. */
  permissionGroups: PermissionGroup[];
}

export interface AssignRolesBootstrap {
  globalRoles: AssignRoleTypeBootstrap;
  projectRoles: AssignRoleTypeBootstrap;
  slaveRoles: AssignRoleTypeBootstrap;
  /** Cards rendered per page, from the MAX_ROWS system property */
  pageSize: number;
  /**
   * Whether realm lookups can tell found from not-found entries; the server
   * only asks the security realm for users with Overall/SystemRead.
   */
  canCheckRealm: boolean;
}
