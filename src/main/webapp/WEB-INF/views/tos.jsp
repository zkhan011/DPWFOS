<%@ page pageEncoding="UTF-8" contentType="text/html;charset=UTF-8" %>
<%@ taglib prefix="c" uri="jakarta.tags.core" %>
<%@ include file="operations-header.jspf" %>
<div class="page-title"><h1>TOS job orders</h1></div>
<section class="panel" id="test-jobs">
<div class="section-title"><div><p class="eyebrow">TOS → FOS → FMS</p><h2>Test job mapping</h2></div>
<span class="pill">Preview only · No FMS delivery</span></div>
<p>Compare each Recap assignment with the VehicleJob FOS would send. A preview never queues a job or changes a vehicle position. Scheduled polling runs independently.</p>
<form id="preview-form" method="post" action="<c:url value='/admin/tos/test'/>" data-example="<c:url value='/admin/tos/example'/>">
<input type="hidden" name="${_csrf.parameterName}" value="${_csrf.token}">
<div class="test-grid">
<label>Source<select id="preview-source"><option value="sim">Simulated TOS · editable Recap</option><option value="real">Real TOS · live Recap query</option></select></label>
<label id="rule-picker">Mapping rules<select name="rules" id="test-rules"><option value="example">Example rules · isolated test</option><option value="active">Active FOS rules</option></select></label>
</div>
<div id="test-edit">
<label>Test vehicle position key<input name="position" id="test-position" list="test-keys" maxlength="128" value="QC01" required></label>
<datalist id="test-keys"><c:forEach items="${locations}" var="loc"><option value="<c:out value='${loc}'/>"></option></c:forEach></datalist>
<p class="fine" id="rules-help">Example rules use QC01. This position applies to all test rows. Switch to active rules to check your own mappings.</p>
<label>Simulated TOS output<textarea rows="9" name="payload" id="test-input" spellcheck="false" required maxlength="262144"></textarea></label>
<div class="inline-form"><label>Example move<select id="test-move"><option value="DSCH">Discharge · DSCH</option><option value="LOAD">Load · LOAD</option><option value="YARD">Yard move · YARD</option></select></label>
<button type="button" id="reset-test">Load example</button></div>
</div>
<div id="real-help" hidden>
<p><strong>${count} eligible vehicles</strong> · <c:out value="${source}"/></p>
<p>Uses the saved connection, latest vehicle positions and active rules. Check <a href="#connection">polling settings</a> if no vehicles appear.</p>
<c:if test="${!enabled or !control.adapter_enabled}"><p class="notice">Enable TOS processing in Configuration and the adapter below to query real TOS. You can leave scheduling and dispatch off.</p></c:if>
</div>
<button class="primary" id="run-preview" data-real="${enabled and control.adapter_enabled}">Preview simulated TOS</button>
<a class="button" href="<c:url value='/admin/configuration'/>">Edit configuration</a>
</form>
<p id="test-summary" role="status"></p>
<div id="comparison" hidden>
<label>Assignment<select id="assignment-list"></select></label>
<p class="notice" id="test-reason" hidden></p>
<a id="last-receipt" data-base="<c:url value='/admin/messages/'/>" hidden>View previous request and FMS response</a>
<div class="test-grid"><div><h3>TOS output · Recap rows</h3><pre id="source-json"></pre></div>
<div><h3 id="target-label">FMS input · VehicleJob</h3><pre id="target-json"></pre></div></div>
<p class="fine">Only agreed Recap fields appear here. FOS generates preview IDs and timestamps. The FMS panel shows the proposed request. Open <a href="<c:url value='/admin/messages'/>">Message history</a> to inspect the receiver response after sending.</p>
<div id="trace"><h3>Field mapping</h3><div class="table-wrap"><table><thead><tr><th>TOS field or rule</th><th>Input</th><th>FMS field</th><th>Output</th></tr></thead><tbody id="mapping-table"></tbody></table></div></div>
</div>
</section>
<section class="panel" id="connection"><h2>Polling connection</h2>
<p>Paste the base URL or a Recap Listing URL with its generated query. FOS builds fresh filters for eligible vehicles.</p>
<form method="post" action="<c:url value='/admin/tos/connection'/>">
<input type="hidden" name="${_csrf.parameterName}" value="${_csrf.token}">
<input type="hidden" name="revision" value="<c:out value='${connection.revision}'/>">
<label>TOS polling URL<input type="text" inputmode="url" maxlength="16384" name="endpoint" value="<c:out value='${empty connection.endpoint ? defaultUrl : connection.endpoint}'/>"></label>
<label><input type="checkbox" role="switch" name="approveHost"> Approve this hostname for the TOS polling connection</label>
<label>HTTP headers<select name="action"><option value="auto">Keep saved headers unless replacements are entered</option><option value="replace">Replace override headers with the values below</option><option value="reset">Restore deployment URL and headers</option></select></label>
<label>Replacement headers, one per line<textarea name="headers" rows="3" maxlength="16384" autocomplete="off" spellcheck="false" placeholder="Accept: application/json"></textarea></label>
<p class="fine">Saved override headers: <c:out value="${empty connection.header_names ? 'None' : connection.header_names}"/>. Accept: application/json and Content-Type: application/json require no encryption key. Other values are encrypted. A URL override uses its own credentials.</p>
<button class="primary">Save polling connection</button></form></section>
<section class="panel">
<h2>Real TOS → FOS → real FMS</h2>
<p>Recap <c:out value="${source}"/> · Authorization header configured <c:out value="${auth}"/></p>
<p>FMS <c:out value="${receiver}"/> · <a href="<c:url value='/admin/endpoints'/>">Endpoint settings</a></p>
<p role="status"><c:out value="${issue}"/> · Deployment enabled ${enabled} · Dispatch enabled ${dispatch} · Rule version <c:out value="${version}"/></p>
<c:if test="${pickup}"><p class="notice">Single LOAD pickup rule enabled. Only one non-twin pickup per container and vessel visit is supported. Other moves require a configured assignment field.</p></c:if>
<c:if test="${not empty missing}"><p class="notice">Review configuration for <c:out value="${missing}"/></p></c:if>
<form method="post" class="inline-form" action="<c:url value='/admin/tos/settings'/>">
<input type="hidden" name="${_csrf.parameterName}" value="${_csrf.token}">
<label><input type="checkbox" role="switch" name="adapter" ${control.adapter_enabled ? 'checked' : ''}> Adapter</label>
<label><input type="checkbox" role="switch" name="scheduled" ${control.scheduler_enabled ? 'checked' : ''}> Schedule polling</label>
<label>Interval in seconds<input name="interval" type="number" min="1" max="86400" value="${control.interval_seconds}" required></label>
<button>Save settings</button></form>
<p>${count} eligible vehicles · ${control.running ? 'Polling' : 'Idle'} · Last attempt ${control.last_attempt} · Last success ${control.last_success} · Next due ${control.next_poll}</p>
<p><c:out value="${control.result}"/></p>
<form id="tos-poll" action="<c:url value='/admin/tos/poll'/>" method="post">
<input type="hidden" name="${_csrf.parameterName}" value="${_csrf.token}">
<button ${!enabled or !control.adapter_enabled ? 'disabled' : ''} name="preview" value="true">Preview TOS Jobs</button>
<button ${!enabled or !control.adapter_enabled ? 'disabled' : ''} name="preview" value="false" class="primary">Poll now · Process jobs</button></form>
<c:if test="${!enabled}"><p class="fine">Real TOS polling is disabled in this deployment. Use the simulated preview above for a local test.</p></c:if>
<pre id="poll-output" role="status"></pre>
<p>Disabling polling lets the current cycle finish. Committed jobs continue through delivery workers.</p>
<p>Simulator enabled ${sim.enabled} · FMS mode <c:out value="${sim.mode}"/> <c:if test="${sim.mode == 'REAL'}"><c:out value="${sim.fms_url}"/></c:if></p>
<a class="button" href="<c:url value='/admin#simulator'/>">Simulated TOS · real or mock FMS</a>
<a href="<c:url value='/admin#modules'/>">Simulator controls</a>
</section>
<section class="panel" id="positions"><h2>Vehicle sessions and positions</h2>
<p>FOS uses the last known real position after ${freshSeconds} seconds without an update. Verify the vehicle’s actual location before confirming a missing or outdated position. Confirmation can release waiting jobs.</p>
<h3>Approve a location mapping</h3>
<p>Use the exact currentPos reported by FMS. A mapping applies to all vehicles reporting this key and can release held jobs on the next poll. Only map a key that uniquely identifies a location. Do not map generic values such as UNKNOWN.</p>
<form id="location-mapping" action="<c:url value='/admin/tos/location-mapping'/>" method="post">
<input type="hidden" name="${_csrf.parameterName}" value="${_csrf.token}">
<label>VehicleStatus currentPos<input name="currentPos" list="observed-keys" maxlength="128" required value="<c:out value='${param.positionKey}'/>"></label>
<datalist id="observed-keys"><c:forEach var="row" items="${positions}"><c:if test="${row.origin == 'REAL' and not empty row.current_pos}"><option value="<c:out value='${row.current_pos}'/>"><c:out value="${row.vehicle_id}"/></option></c:if></c:forEach></datalist>
<label>Position type<select name="type" required><option value="">Choose type</option><option value="QC">Quay crane</option><option value="YARD">Yard</option></select></label>
<label>Crane ID or yard block ID<input name="facility" required maxlength="128"></label>
<label>Bay (required for yard)<input name="bay" maxlength="128"></label>
<label>Lane number<input name="lane" required maxlength="128"></label>
<label><input type="checkbox" name="approved" value="true" required> I verified this location for every vehicle using this key.</label>
<button type="submit">Approve mapping</button></form>
<p id="mapping-result" role="status"></p>
<c:if test="${not empty savedMappings}"><details><summary>Admin-approved mappings</summary>
<c:forEach var="entry" items="${savedMappings}"><p><strong><c:out value="${entry.position_key}"/></strong> · <c:out value="${entry.detail}"/> · <c:out value="${entry.approved_by}"/></p></c:forEach></details></c:if>
<h3>Confirm a vehicle position</h3>
<c:choose><c:when test="${empty locations}"><p>Approve a mapping above to enable manual confirmation.</p></c:when>
<c:otherwise><form id="manual-position" action="<c:url value='/admin/tos/manual-position'/>" method="post">
<input type="hidden" name="${_csrf.parameterName}" value="${_csrf.token}">
<label>Logged-in real vehicle ID<input name="vehicle" required maxlength="128" list="real-vehicles"></label>
<datalist id="real-vehicles"><c:forEach var="row" items="${positions}"><c:if test="${row.origin == 'REAL' and row.eligible}"><option value="<c:out value='${row.vehicle_id}'/>"></option></c:if></c:forEach></datalist>
<label>Verified currentPos<select name="currentPos" required><option value="">Choose location</option>
<c:forEach var="key" items="${locations}"><option><c:out value="${key}"/></option></c:forEach></select></label>
<button type="submit">Confirm real position</button></form>
<p id="position-result" role="status"></p></c:otherwise></c:choose>
<div class="table-wrap"><table><thead><tr><th>Origin</th><th>Vehicle</th><th>Session</th><th>Eligible</th><th>Last known</th><th>Source</th><th>Observed</th><th>Fresh at page load</th></tr></thead><tbody>
<c:forEach var="row" items="${positions}"><tr><td>${row.origin}</td><td><c:out value="${row.vehicle_id}"/></td><td>${row.action} ${row.event_time}</td><td>${row.eligible}</td><td><c:out value="${row.current_pos}"/></td><td><c:choose><c:when test="${not empty row.manual_by}">Manual · <c:out value="${row.manual_by}"/></c:when><c:when test="${not empty row.current_pos}">VehicleStatus</c:when></c:choose></td><td>${row.observed}</td><td>${row.fresh}</td></tr></c:forEach>
</tbody></table></div></section>
<section class="panel"><h2>Assignment history</h2>
<div class="table-wrap"><table><thead><tr><th>Origin</th><th>Vehicle</th><th>Source assignment</th><th>Revision</th><th>Job</th><th>Latest stage or command</th></tr></thead><tbody>
<c:forEach var="row" items="${assignments}"><tr><td><c:out value="${row.origin}"/></td><td><c:out value="${row.vehicle_id}"/></td><td><c:out value="${row.source_id}"/></td><td>${row.revision}</td><td>${row.job_id}</td><td><c:out value="${row.last_state}"/></td></tr></c:forEach>
</tbody></table></div></section>
<section class="panel"><h2>Recent commands</h2>
<div class="table-wrap"><table><thead><tr><th>Origin / vehicle</th><th>Assignment / job</th><th>Message / receipt</th><th>Delivery</th><th>Source</th></tr></thead><tbody>
<c:forEach var="row" items="${commands}"><tr><td><c:out value="${row.origin}"/> · <c:out value="${row.vehicle_id}"/></td>
<td><c:out value="${row.source_id}"/><br>${row.job_id}</td><td><c:out value="${row.msg_id}"/><br><a href="<c:url value='/admin/messages/${row.receipt_id}'/>">${row.receipt_id}</a></td>
<td><c:out value="${row.state}"/></td><td><details><summary>Raw rows</summary><pre><c:out value="${row.raw_source}"/></pre></details></td></tr></c:forEach>
</tbody></table></div><p>Open a receipt for the outbound payload, attempts, FMS responses and recovery actions.</p></section>
<section class="panel"><h2>Hold history</h2><c:if test="${empty holds}"><p>No held rows.</p></c:if>
<c:forEach var="row" items="${holds}"><details><summary>${row.last_seen} · <c:out value="${row.origin}"/> · <c:out value="${row.vehicle_id}"/> · <c:out value="${row.source_id}"/> · <c:out value="${row.reason}"/></summary><pre><c:out value="${row.raw_source}"/></pre></details></c:forEach></section>
<script src="<c:url value='/admin/assets/tos.js'/>" defer></script>
<%@ include file="operations-footer.jspf" %>
