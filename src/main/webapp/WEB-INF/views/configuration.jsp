<%@ page pageEncoding="UTF-8" contentType="text/html;charset=UTF-8" %>
<%@ taglib prefix="c" uri="jakarta.tags.core" %>
<%@ include file="operations-header.jspf" %>
<div class="page-title"><h1>Configuration</h1><a class="button primary" href="<c:url value='/admin/tos#test-jobs'/>">Test TOS mapping</a></div>
<section class="panel"><h2>Connections and operations</h2>
<p>Choose a task to change a connection, approve a location or control a running module.</p>
<div class="inline-form">
<a class="button" href="<c:url value='/admin/tos#connection'/>">TOS URL, headers and polling schedule</a>
<a class="button" href="<c:url value='/admin/tos#positions'/>">Vehicle positions</a>
<a class="button" href="<c:url value='/admin/endpoints'/>">FMS and TOS endpoints</a>
<a class="button" href="<c:url value='/admin/vehicle-profiles'/>">Vehicle login profiles</a>
<a class="button" href="<c:url value='/admin#modules'/>">Module controls</a>
<a class="button" href="<c:url value='/admin/control-center'/>">Session and delivery limits</a>
</div></section>
<section class="panel"><h2>Service settings</h2>
<p>Save one section at a time. Changes take effect on this FOS server without a restart. A broker change can briefly interrupt its connection. Check the control center after saving.</p>
<p class="fine">Each field shows the active value. Leave an override empty or select Default to inherit the deployment setting. Lists use commas. Mappings use JSON objects.</p>
<label>Find a setting<input id="find-setting" type="search" placeholder="Try priority, queue, timeout or fos.tos"></label>
<p role="status" id="setting-count"></p>
<c:forEach var="group" items="${groups}"><details class="config-group"><summary><c:out value="${group.key}"/> · ${group.value.size()} settings</summary>
<form method="post">
<input type="hidden" name="${_csrf.parameterName}" value="${_csrf.token}">
<input type="hidden" name="revision" value="${revision}">
<input type="hidden" name="group" value="<c:out value='${group.key}'/>">
<div class="config-grid">
<c:forEach var="key" items="${group.value}"><div><c:choose><c:when test="${booleanKeys.contains(key)}">
<fieldset class="toggle-group"><legend><c:out value="${labels[key]}"/></legend>
<p class="setting-help"><c:out value="${help[key]}"/></p>
<c:forEach var="choice" items="Default,On,Off"><c:set var="v" value="${choice == 'Default' ? '' : (choice == 'On' ? 'true' : 'false')}"/>
<label><input type="radio" name="${key}" value="${v}" ${(empty saved[key] and empty v) or saved[key] == v ? 'checked' : ''}><span>${choice}</span></label></c:forEach>
</fieldset>
</c:when><c:otherwise><label><c:out value="${labels[key]}"/>
<span class="setting-help"><c:out value="${help[key]}"/></span>
<c:choose><c:when test="${mappingKeys.contains(key)}"><textarea name="${key}" rows="3" maxlength="32768" placeholder="Use deployment mapping"><c:out value="${saved[key]}"/></textarea></c:when>
<c:otherwise><input name="${key}" maxlength="32768" placeholder="Use deployment value" value="<c:out value='${saved[key]}'/>"></c:otherwise></c:choose>
</label></c:otherwise></c:choose>
<small>Active · <c:out value="${empty active[key] ? 'Service default' : active[key]}"/></small><code><c:out value="${key}"/></code>
</div></c:forEach></div>
<button class="primary">Save and apply · <c:out value="${group.key}"/></button></form></details></c:forEach></section>
<script src="<c:url value='/admin/assets/configuration.js'/>" defer></script>
<%@ include file="operations-footer.jspf" %>
