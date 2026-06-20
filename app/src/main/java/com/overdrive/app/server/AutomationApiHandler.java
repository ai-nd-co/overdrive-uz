package com.overdrive.app.server;

import com.overdrive.app.automation.Automation;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.URLDecoder;

/**
 * REST surface for the JS automation engine, used by the web editor (automation.html).
 *
 *   GET  /api/automation/state                 -> { enabled, dryRun, triggers[], scenarios[] }
 *   POST /api/automation/state  { enabled?, dryRun? }
 *   GET  /api/automation/scenarios             -> { scenarios[] }
 *   GET  /api/automation/scenario?name=foo.js  -> { name, source }
 *   POST /api/automation/scenario { name, source }   (save + reload)
 *   DELETE /api/automation/scenario?name=foo.js      (delete + reload)
 *   POST /api/automation/fire   { type }       -> { ran, type }   (manual test fire)
 *   GET  /api/automation/audit                 -> { lines[] }
 */
public class AutomationApiHandler {

    public static boolean handle(String method, String path, String body, OutputStream out) throws Exception {
        String route = path;
        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) { route = path.substring(0, q); query = path.substring(q + 1); }

        if (route.equals("/api/automation/state")) {
            if (method.equalsIgnoreCase("POST")) {
                JSONObject in;
                try { in = new JSONObject((body == null || body.trim().isEmpty()) ? "{}" : body); }
                catch (Exception e) { HttpResponse.sendError(out, 400, "invalid JSON body"); return true; }
                if (in.has("enabled")) {
                    if (!(in.opt("enabled") instanceof Boolean)) { HttpResponse.sendError(out, 400, "enabled must be a boolean"); return true; }
                    Automation.INSTANCE.setEnabled(in.getBoolean("enabled"));
                }
                if (in.has("dryRun")) {
                    if (!(in.opt("dryRun") instanceof Boolean)) { HttpResponse.sendError(out, 400, "dryRun must be a boolean"); return true; }
                    Automation.INSTANCE.setDryRun(in.getBoolean("dryRun"));
                }
            }
            HttpResponse.sendJson(out, stateJson().toString());
            return true;
        }

        if (route.equals("/api/automation/scenarios")) {
            JSONObject o = new JSONObject();
            o.put("scenarios", new JSONArray(Automation.INSTANCE.listScenarios()));
            HttpResponse.sendJson(out, o.toString());
            return true;
        }

        if (route.equals("/api/automation/scenario")) {
            if (method.equalsIgnoreCase("GET")) {
                String name = queryParam(query, "name");
                String src = (name == null) ? null : Automation.INSTANCE.readScenario(name);
                if (src == null) { HttpResponse.sendError(out, 404, "scenario not found"); return true; }
                JSONObject o = new JSONObject();
                o.put("name", name);
                o.put("source", src);
                HttpResponse.sendJson(out, o.toString());
                return true;
            }
            if (method.equalsIgnoreCase("POST") || method.equalsIgnoreCase("PUT")) {
                JSONObject in;
                try { in = new JSONObject(body == null ? "" : body); }
                catch (Exception e) { HttpResponse.sendError(out, 400, "invalid JSON body"); return true; }
                Object nameRaw = in.opt("name");
                Object sourceRaw = in.opt("source");
                if (!(nameRaw instanceof String) || ((String) nameRaw).isEmpty()) {
                    HttpResponse.sendError(out, 400, "name must be a non-empty string"); return true;
                }
                if (!(sourceRaw instanceof String)) {
                    HttpResponse.sendError(out, 400, "source must be a string"); return true;
                }
                String name = (String) nameRaw;
                String source = (String) sourceRaw;
                if (!Automation.INSTANCE.saveScenario(name, source)) {
                    HttpResponse.sendError(out, 400, "save failed: name must be a .js basename and the script must load without error");
                    return true;
                }
                HttpResponse.sendJson(out, stateJson().toString());
                return true;
            }
            if (method.equalsIgnoreCase("DELETE")) {
                String name = queryParam(query, "name");
                if (name == null || !Automation.INSTANCE.deleteScenario(name)) {
                    HttpResponse.sendError(out, 400, "invalid scenario name");
                    return true;
                }
                HttpResponse.sendJson(out, stateJson().toString());
                return true;
            }
        }

        if (route.equals("/api/automation/fire") && method.equalsIgnoreCase("POST")) {
            JSONObject in;
            try { in = new JSONObject(body == null ? "" : body); }
            catch (Exception e) { HttpResponse.sendError(out, 400, "invalid JSON body"); return true; }
            Object typeRaw = in.opt("type");
            if (!(typeRaw instanceof String) || ((String) typeRaw).isEmpty()) {
                HttpResponse.sendError(out, 400, "type must be a non-empty string");
                return true;
            }
            String type = (String) typeRaw;
            int ran = Automation.INSTANCE.fireManual(type);
            JSONObject o = new JSONObject();
            o.put("ran", ran);
            o.put("type", type);
            HttpResponse.sendJson(out, o.toString());
            return true;
        }

        if (route.equals("/api/automation/audit") && method.equalsIgnoreCase("GET")) {
            JSONObject o = new JSONObject();
            o.put("lines", new JSONArray(Automation.INSTANCE.readAudit(200)));
            HttpResponse.sendJson(out, o.toString());
            return true;
        }

        // Manual lever: close glass back to the parked snapshot (no vent, no preset).
        //   POST /api/automation/refresh-air/restore { dryRun? }
        if (route.equals("/api/automation/refresh-air/restore") && method.equalsIgnoreCase("POST")) {
            com.overdrive.app.automation.refresh.RefreshAirManager mgr =
                    com.overdrive.app.automation.refresh.RefreshAirManager.INSTANCE;
            boolean dry = false;
            if (body != null && !body.trim().isEmpty()) {
                JSONObject in;
                try { in = new JSONObject(body); }
                catch (Exception e) { HttpResponse.sendError(out, 400, "invalid JSON body"); return true; }
                if (in.has("dryRun")) {
                    if (!(in.opt("dryRun") instanceof Boolean)) { HttpResponse.sendError(out, 400, "dryRun must be a boolean"); return true; }
                    dry = in.getBoolean("dryRun");
                }
            }
            if (mgr.isRunning()) { HttpResponse.sendError(out, 409, "a Refresh Air run is already in progress"); return true; }
            HttpResponse.sendJson(out, new JSONObject(mgr.restoreLast(dry).toJson()).toString());
            return true;
        }

        // Read/write the persisted Refresh Air config — the in-app settings screen uses this.
        //   GET  /api/automation/refresh-air/config            -> the full refreshAir config section
        //   POST /api/automation/refresh-air/config { ...keys } -> merge + persist (ranges clamped on read)
        if (route.equals("/api/automation/refresh-air/config")) {
            if (method.equalsIgnoreCase("POST")) {
                if (body == null || body.trim().isEmpty()) { HttpResponse.sendError(out, 400, "empty body"); return true; }
                JSONObject in;
                try { in = new JSONObject(body); }
                catch (Exception e) { HttpResponse.sendError(out, 400, "invalid JSON body"); return true; }
                boolean ok = com.overdrive.app.config.UnifiedConfigManager.updateSection("refreshAir", in);
                if (!ok) { HttpResponse.sendError(out, 500, "failed to persist refreshAir config"); return true; }
                // Echo the merged config back so the UI re-syncs to the persisted truth.
                HttpResponse.sendJson(out, com.overdrive.app.config.UnifiedConfigManager.getRefreshAir().toString());
                return true;
            }
            HttpResponse.sendJson(out, com.overdrive.app.config.UnifiedConfigManager.getRefreshAir().toString());
            return true;
        }

        // Refresh Air vent: open glass for a flush -> hold -> close back to parked snapshot -> climate preset.
        //   GET  /api/automation/refresh-air            -> { running, onWakeEnabled, parkedSnapshot, last{...} }
        //   POST /api/automation/refresh-air { dryRun? } -> starts a run (dryRun omitted = use config; false = LIVE)
        if (route.equals("/api/automation/refresh-air")) {
            com.overdrive.app.automation.refresh.RefreshAirManager mgr =
                    com.overdrive.app.automation.refresh.RefreshAirManager.INSTANCE;
            if (method.equalsIgnoreCase("POST")) {
                Boolean dryOverride = null;
                if (body != null && !body.trim().isEmpty()) {
                    JSONObject in;
                    try { in = new JSONObject(body); }
                    catch (Exception e) { HttpResponse.sendError(out, 400, "invalid JSON body"); return true; }
                    if (in.has("dryRun")) {
                        if (!(in.opt("dryRun") instanceof Boolean)) { HttpResponse.sendError(out, 400, "dryRun must be a boolean"); return true; }
                        dryOverride = in.getBoolean("dryRun");
                    }
                }
                boolean accepted = mgr.runAsync(dryOverride);
                if (!accepted) { HttpResponse.sendError(out, 409, "a Refresh Air operation is already in flight"); return true; }
                JSONObject o = new JSONObject();
                o.put("started", true);
                o.put("dryRun", dryOverride != null ? dryOverride.booleanValue() : mgr.dryRunConfigured());
                HttpResponse.sendJson(out, o.toString());
                return true;
            }
            JSONObject o = new JSONObject();
            o.put("running", mgr.isRunning());
            o.put("onWakeEnabled", mgr.onWakeEnabled());
            o.put("dryRunConfigured", mgr.dryRunConfigured());
            o.put("parkedSnapshot", mgr.hasParkedSnapshot());
            o.put("last", new JSONObject(mgr.lastResultJson()));
            HttpResponse.sendJson(out, o.toString());
            return true;
        }

        HttpResponse.sendError(out, 404, "Unknown automation route: " + route);
        return true;
    }

    private static JSONObject stateJson() throws org.json.JSONException {
        JSONObject o = new JSONObject();
        o.put("enabled", Automation.INSTANCE.isEnabled());
        o.put("dryRun", Automation.INSTANCE.isDryRun());
        o.put("triggers", new JSONArray(Automation.INSTANCE.triggerTypesList()));
        o.put("scenarios", new JSONArray(Automation.INSTANCE.listScenarios()));
        return o;
    }

    private static String queryParam(String query, String key) {
        if (query == null) return null;
        for (String p : query.split("&")) {
            int eq = p.indexOf('=');
            if (eq > 0 && p.substring(0, eq).equals(key)) {
                try { return URLDecoder.decode(p.substring(eq + 1), "UTF-8"); }
                catch (Exception e) { return p.substring(eq + 1); }
            }
        }
        return null;
    }
}
