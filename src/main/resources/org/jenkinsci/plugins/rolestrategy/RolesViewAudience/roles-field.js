/*
 * Gives the role search inside a .role-strategy-roles-view-audience the message that element carries for when no role
 * matches, as the search element reads its messages from its own data-message-* attributes.
 */
Behaviour.specify(".role-strategy-roles-view-audience", "role-strategy-roles-view-audience", 0, function (field) {
  "use strict";
  var message = field.dataset.messageNoRoles;
  var search = field.querySelector("auth-commons-principal-search");
  if (message && search) {
    search.dataset.messageNoRoles = message;
  }
});
