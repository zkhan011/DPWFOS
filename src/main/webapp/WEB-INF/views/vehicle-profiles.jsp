<%@ page pageEncoding="UTF-8" contentType="text/html;charset=UTF-8" %>
<%@ taglib prefix="c" uri="jakarta.tags.core" %>
<%@ include file="operations-header.jspf" %>
<div class="page-title"><h1>Vehicle login profiles</h1></div>
<section class="panel"><h2>Allow an FMS operator</h2>
<p>Use the exact vehicleId and userId sent by FMS. Each profile grants one operator access to one vehicle.</p>
<form method="post" class="filter-grid" action="<c:url value='/admin/vehicle-profiles'/>">
<input type="hidden" name="${_csrf.parameterName}" value="${_csrf.token}">
<input type="hidden" name="enabled" value="true">
<label>Vehicle ID<input required maxlength="128" name="vehicle" placeholder="T1449"></label>
<label>Operator user ID<input required maxlength="128" name="operator" placeholder="operator123"></label>
<button class="primary">Allow login</button></form></section>
<section class="panel"><h2>Authorized profiles</h2>
<form class="filter-grid" method="get"><label>Find by vehicle or operator ID<input name="search" maxlength="128" value="<c:out value='${search}'/>"></label><button>Search</button></form>
<div class="table-wrap"><table><thead><tr><th>Vehicle</th><th>Operator</th><th>Status</th><th>Changed by</th><th>Action</th></tr></thead><tbody>
<c:if test="${empty profiles}"><tr><td colspan="5" class="empty">No matching profiles.</td></tr></c:if>
<c:forEach var="row" items="${profiles}"><tr><td><c:out value="${row.vehicle_id}"/></td><td><c:out value="${row.user_id}"/></td>
<td>${row.enabled ? 'Allowed' : 'Disabled'}</td><td><c:out value="${row.updated_by}"/><small class="cell-sub"><c:out value="${row.updated_at}"/></small></td>
<td><form method="post" action="<c:url value='/admin/vehicle-profiles'/>"><input type="hidden" name="${_csrf.parameterName}" value="${_csrf.token}">
<input type="hidden" name="vehicle" value="<c:out value='${row.vehicle_id}'/>"><input type="hidden" name="operator" value="<c:out value='${row.user_id}'/>">
<input type="hidden" name="enabled" value="${!row.enabled}"><button>${row.enabled ? 'Disable login' : 'Allow login'}</button></form></td></tr></c:forEach></tbody></table></div>
<p class="fine">Disabling a profile immediately closes its active real FOS session. Enabling it requires the operator to log in again from FMS.</p>
<c:forEach var="direction" items="Previous,Next"><c:if test="${direction == 'Previous' ? page > 0 : more}">
<c:url var="link" value="/admin/vehicle-profiles"><c:param name="page" value="${page + (direction == 'Previous' ? -1 : 1)}"/><c:param name="search" value="${search}"/></c:url>
<a class="button" href="<c:out value='${link}'/>">${direction}</a></c:if></c:forEach></section>
<%@ include file="operations-footer.jspf" %>
