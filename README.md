Role Strategy plugin
====================

[![Join the chat at https://gitter.im/jenkinsci/role-strategy-plugin](https://badges.gitter.im/jenkinsci/role-strategy-plugin.svg)](https://gitter.im/jenkinsci/role-strategy-plugin?utm_source=badge&utm_medium=badge&utm_campaign=pr-badge&utm_content=badge)
[![Jenkins Plugin](https://img.shields.io/jenkins/plugin/v/role-strategy.svg)](https://plugins.jenkins.io/role-strategy)
[![GitHub release](https://img.shields.io/github/release/jenkinsci/role-strategy-plugin.svg?label=changelog)](https://github.com/jenkinsci/role-strategy-plugin/releases/latest)
[![Jenkins Plugin Installs](https://img.shields.io/jenkins/plugin/i/role-strategy.svg?color=blue)](https://plugins.jenkins.io/role-strategy)

## About this plugin

The Role Strategy plugin is meant to be used from [Jenkins](https://jenkins.io) to add a new role-based mechanism to manage users' permissions. 
Supported features

* Creating **global roles**, such as admin, job creator, anonymous, etc., allowing to set Overall, Agent, Job, Run, View and SCM permissions on a global basis.
* Creating **item roles**, allowing to set item specific permissions (e.g Job, Run or Credentials) on Jobs, Pipelines and Folders.
* Creating **agent roles**, allowing to set agent specific permissions.
* Assigning these roles to users and user groups
* Extending roles and permissions matching via [Macro extensions](./docs/MACROS.md)

## Usage

### Installing and enabling the plugin

The Role Strategy plugin can be installed from any Jenkins installation connected to the Internet using the **Plugin Manager** screen.
Activate the Role-Based Strategy by using the standard _Manage Jenkins > Configure Global Security_ screen:

![Configure Security](/docs/images/configureSecurity.png)

After the installation, the plugin can be configured using the _Role Management_ screen accessible from _Manage Jenkins_ .

### Configuring roles

You can define roles by using the _Manages Roles_ screen. It is possible to define global, item and agent specific roles.

* Global roles apply to any item in Jenkins and override *anything* you specify in the Item Roles. That is, when you give a role the
  right `Job/Read` in the Global Roles, then this role is allowed to read all Jobs, no matter what you specify in the Item Roles.
  Giving `Job/Create` in a global role will allow to create jobs of any name.
* Item roles can be scoped to folders instead of a pattern: choose _Folders_ under _Applies to_ and pick one or more folders. The role then
  applies to each folder and to everything inside it, compared by whole path segments, so `Team/Special` covers `Team/Special` and
  `Team/Special/Nested/build` but not `Team/Special-old`. No regular expressions are involved. Folders that do not exist yet can be entered by
  their full name. With Configuration as Code, use `folders` instead of `pattern`:
  ```yaml
  jenkins:
    authorizationStrategy:
      roleBased:
        roles:
          items:
            - name: "special-builders"
              folders:
                - "Team/Special"
              permissions:
                - "Job/Build"
              entries:
                - group: "special-team"
  ```
  As with patterns, `Job/Read` on an item only takes effect when the user can also read its parent folders (for example through a global role).
* Agent roles can likewise be scoped to a list of agents instead of a pattern: choose _Agents_ under _Applies to_ and pick one or more agents.
  The role then applies to exactly those agents, compared by exact name. Agents that do not exist yet can be entered by name. The built-in node
  cannot be listed; use a pattern role for it. With Configuration as Code, use `agents` instead of `pattern`:
  ```yaml
  jenkins:
    authorizationStrategy:
      roleBased:
        roles:
          agents:
            - name: "linux-builders"
              agents:
                - "linux-1"
                - "linux-2"
              permissions:
                - "Agent/Build"
              entries:
                - group: "linux-team"
  ```
* For item and agent roles you can set a regular expression pattern for matching items. The regular expression aimes at matching the full item name.
  * For example, if you set the field to `Roger-.*`, then the role will match all jobs which name starts with `Roger-`. 
  * Patterns are case-sensitive. To perform a case-insensitive match, use `(?i)` notation: upper, `Roger-.*` vs. lower, `roger-.*` 
    vs. case-insensitive, `(?i)roger-.*`. 
  * Folders can be matched using expressions like `^foo/bar.*`. To access jobs inside a folder, the folder itself must also be accessible to the
    user. This can be achieved with a single pattern like `(?i)folder($|/.*)` when the permissions on the folder can be the same as for the jobs.
    If different permissions need to be configured 2 different roles need to be created, e.g. `(?i)folder` and `(?i)folder/.*`. Note that job names
    inside folders are case-sensitive, though this is probably a bug in the folders plugin [JENKINS-67695](https://issues.jenkins.io/browse/JENKINS-67695).
    Case sensitivity can be enabled with `(?-i)`, e.g. `(?i)folder/(?-i).*`
  * Create permissions on item level can only reliably work when the `Naming Strategy` is set to `Role-Based strategy` in the global configuration
    for `Restrict project naming`. You should see a warning in the administrative monitors if it is not enabled.
    Only jobs matching the pattern can be created. When granting `Job/Create` you should also grant `Job/Configure` and `Job/Read` otherwise you will
    be able to create new jobs but you will not be able to configure them. Global Permissions are not required.


![Managing roles](/docs/images/manageRoles.png)

#### Permission Templates
Permission Templates simplify the administration of roles when you need to maintain many roles with identical permissions but different patterns.
Templates are only available for _Item Roles_. The permissions of roles based on a template can't be modified directly. Modifying the template will
immediately modify the linked roles after saving the changes.

Deleting a template that is still in use requires confirmation. In case you still delete it, the roles stay with the given permissions but the
correlation to the template is removed.

### Assigning roles

You can assign roles to users and user groups using the _Assign Roles_ screen

* User groups represent authorities provided by the Security Realm (e.g. Active Directory or LDAP plugin can provide groups)
* There are also two built-in groups: `authenticated` (users who logged in) and `anonymous` (any user, including ones who have not logged in)
* Hovering over the header or footer row will show a tooltip with the permissions associated to the role and the pattern.
* Hovering over a checkbox will show a tooltip with role, user/group and pattern.

#### Working with many roles
To ensure a responsive UI the item assignment works with pagination. With many roles the tooltips and the highlighter might still be a bit laggy.
Applying a role filter will make them work smoothly usually.

By default the number of rows is limited to 50 for the item role assignment page. You can change this by setting the system property
`com.michelin.cio.hudson.plugins.rolestrategy.RoleStrategyConfig.MAX_ROWS` at jvm start or via the script console. The value is capped at 150,
the maximum number of sids the realm-lookup endpoint resolves in a single request.

The number of parameters in a form submission is limited to 10000 by default in Jenkins and the max formsize is limited to 200000 by Jetty.
If you encounter problems when saving the "Manage Roles" due to too many form keys this can be increased by passing the parameter `--maxParamCount=N` 
to the Jenkins java call (See the [Winstone](https://github.com/jenkinsci/winstone) documentation) and setting the system
property `-Dorg.eclipse.jetty.server.Request.maxFormContentSize=n` at jvm start.

![Assign roles](/docs/images/assignRoles.png)

### Delegating role management with optional permissions

By default, only users with the `Jenkins.ADMINISTER` permission can manage roles. However, you can optionally enable more granular permissions to delegate role management to non-admin users:

* **Manage Item Roles and Permissions Templates** (`ITEM_ROLES_ADMIN`): Grants the ability to manage item roles and permission templates without requiring full Jenkins administrator access.
* **Manage Agent Roles** (`AGENT_ROLES_ADMIN`): Grants the ability to manage agent roles without requiring full Jenkins administrator access.

> [!NOTE]
> These roles alone do not permit you to see the other role configurations. If you wish to see the other configurations in read-only format, you can include the `SYSTEM_READ` permission.

For a detailed guide on setting up and testing delegated role management, including example configurations and test scenarios, see [Delegating Role Management](./docs/delegating-role-management/README.md).

> [!NOTE]
> These permissions are alternatives to `Jenkins.ADMINISTER` for role management tasks. Users with `Jenkins.ADMINISTER` always have full access to all role management functionality.
> The `Jenkins.SYSTEM_READ` permission can be enabled either via a system property or by using the [Extended Read Permission Plugin](https://plugins.jenkins.io/extended-read-permission/).

#### Managing roles from a folder

Administrators can let folder owners manage access to their own folders. Check _Allow managing roles from folders_ under
_Role-Based Strategy_ in _Manage Jenkins_ > _Security_ (or set `folderRoleManagement: true` with Configuration as Code, next to `roles`).
It is off by default because, like project-based matrix authorization, it turns `Job/Configure` on a folder into a permission to manage
access to that folder.

Once enabled, anyone with `Job/Configure` on a folder (including multibranch projects and organization folders) can manage roles for that
folder through the _Security_ link in the folder's side panel, without any of the permissions above. The page manages item roles for that folder
and everything inside it, and nothing else:

* Only roles scoped to folders (see _Configuring roles_) are listed, and only when every folder of the role is this folder or inside it.
  Pattern roles are never listed, because a regular expression cannot be guaranteed to stay inside the folder.
* New roles are always scoped to this folder or to folders inside it.
* A role can only grant permissions that the user holds on the folder. Roles in scope that grant more, or that take their permissions from a
  permission template, are shown read-only and cannot be assigned from the folder.
* _Assign Roles_ lists only the roles that can be changed from the folder. Removing a user or group there removes only those assignments;
  the assignments made elsewhere are kept.

Global and agent roles, and permission templates, still require the permissions described above.

#### Enabling the optional permissions

These permissions are disabled by default. To enable them, set the following system properties when starting Jenkins or via the script console:

```groovy
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy

// Enable the optional permissions
RoleBasedAuthorizationStrategy.ITEM_ROLES_ADMIN.setEnabled(true)
RoleBasedAuthorizationStrategy.AGENT_ROLES_ADMIN.setEnabled(true)
```

Or via command line when starting Jenkins:
```bash
java -Dcom.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy.useItemAndAgentRoles=true \
     -jar jenkins.war
```

### Getting roles in pipelines
There are 2 steps available in pipeline jobs that allow to get the roles of the user running the build.
When the build was triggered by a user via the UI or the REST API, the roles of this user are returned. In case the build was triggered
by the times or an SCM event there is no dedicated user available and the `SYSTEM` user is used. This user is considered like an admin and will have all roles.<br/>
With the [Authorize Project](https://plugins.jenkins.io/authorize-project/) plugin, it is possible to make builds triggered by timer or an SCM event
to run as a specific user which is then used or run as `anonymous`. For `anonymous` it means no roles are returned. The user that triggered the build will always take 
precedence over the user that is configured via `Authorize Project`.

#### currentUserGlobalRoles
The step `currentUserGlobalRoles` will return all global roles of the user.

#### currentUserItemRoles
The step `currentUserItemRoles` will return the item roles of the user. By default, it returns only those roles that
match the currently building pipeline. The parameter `showAllRoles` will return all item roles of the user.

### Rest API

The Rest API allows to query the current roles and assignments and to do changes to them.
Please see the [javadoc](https://javadoc.jenkins.io/plugin/role-strategy/com/michelin/cio/hudson/plugins/rolestrategy/RoleBasedAuthorizationStrategy.html) for details and examples.

### Config & Assign role by using Jenkins Script Console or Groovy Hook Script
Configuration management can be used via [Jenkins Script Console](https://www.jenkins.io/doc/book/managing/script-console/) or 
[Groovy Hook Scripts](https://www.jenkins.io/doc/book/managing/groovy-hook-scripts/), following example is creating an admin role & user based on plugin 3.1. 

```groovy
import com.michelin.cio.hudson.plugins.rolestrategy.AuthorizationType
import com.michelin.cio.hudson.plugins.rolestrategy.PermissionEntry
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy
import com.michelin.cio.hudson.plugins.rolestrategy.Role
import com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType
import hudson.security.Permission
import jenkins.model.Jenkins


Jenkins jenkins = Jenkins.get()
def rbas = new RoleBasedAuthorizationStrategy()

/* create admin role */
Set<Permission> permissions = new HashSet<>();
permissions.add(Jenkins.ADMINISTER)
Role adminRole = new Role("admin", permissions)

globalRoleMap = rbas.getRoleMap(RoleType.Global)
globalRoleMap.addRole(adminRole)
/* assign admin role to user 'admin' */
globalRoleMap.assignRole(adminRole, new PermissionEntry(AuthorizationType.USER, 'admin'))
/* assign admin role to group 'administrators' */
globalRoleMap.assignRole(adminRole, new PermissionEntry(AuthorizationType.GROUP, 'administrators'))
jenkins.setAuthorizationStrategy(rbas)

jenkins.save()
```

### Case sensitive mode
In previous versions of this plugin, role assignments where always matched case-sensitive, even when the security realm 
works case-insensitive (as do most of them). As of version 685 the plugin will use the strategy given by the security realm 
to match assigned roles. If for some reason you need the old behaviour, set the property `com.michelin.cio.hudson.plugins.rolestrategy.RoleMap.FORCE_CASE_SENSITIVE`
via command line `jenkins -Dcom.michelin.cio.hudson.plugins.rolestrategy.RoleMap.FORCE_CASE_SENSITIVE=true -war jenkins.war`, set it via the script console or via 
an init hook script.



## License

[MIT License](./LICENSE.md)

## More information

* [Changelog](https://github.com/jenkinsci/role-strategy-plugin/releases)
* [Macro extensions](./docs/MACROS.md)
* [Delegating role management](./docs/delegating-role-management/README.md)
* [Developer documentation](./docs/DEVELOPER.md)
