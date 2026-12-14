<%@ page contentType="text/html;charset=UTF-8" %>
<%@ taglib prefix="c" uri="jakarta.tags.core" %>
<%@ include file="operations-header.jspf" %>
<div class="page-title"><h1>Configuration</h1></div>
<section class="panel"><h2>Live settings</h2>
<a class="button" href="<c:url value='/admin/tos'/>">TOS URL, headers and polling schedule</a>
<a class="button" href="<c:url value='/admin/endpoints'/>">Receiver endpoints</a>
<a class="button" href="<c:url value='/admin/vehicle-profiles'/>">Vehicle login profiles</a>
<a class="button" href="<c:url value='/admin#modules'/>">Module controls</a></section>
<section class="panel"><h2>Service settings</h2>
<p>Save each section and restart FOS to apply it. Leave an override blank to use the deployment value. Mapping fields accept JSON objects. List fields accept comma-separated values.</p>
<c:forEach var="group" items="${groups}"><details><summary><c:out value="${group.key}"/></summary>
<form method="post" class="panel">
<input type="hidden" name="${_csrf.parameterName}" value="${_csrf.token}">
<input type="hidden" name="revision" value="${revision}">
<input type="hidden" name="group" value="<c:out value='${group.key}'/>">
<c:forEach var="key" items="${group.value}"><label><c:out value="${key}"/>
<c:choose><c:when test="${mappingKeys.contains(key)}"><textarea name="<c:out value='${key}'/>" rows="2" maxlength="32768"><c:out value="${saved[key]}"/></textarea></c:when>
<c:otherwise><input name="<c:out value='${key}'/>" maxlength="32768" value="<c:out value='${saved[key]}'/>"></c:otherwise></c:choose>
<small>Current: <c:out value="${empty active[key] ? 'service default' : active[key]}"/></small></label></c:forEach>
<button class="primary">Save <c:out value="${group.key}"/></button></form></details></c:forEach></section>
<%@ include file="operations-footer.jspf" %>
