package triage;

import java.util.*;

/** The small questions the model answers. Same wording as the Python version, so both stay in step.
 *  Step 3 of the design: one big question ("what should I test here?") split into small, fixed ones. */
final class Questions {
    private static Map<String, Object> noul(String ask, String yes, String no) {
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("type", "noul");
        q.put("instructions", ask);
        q.put("criteria", Map.of("true_description", yes, "false_description", no));
        return q;
    }

    private static Map<String, Object> choice(String ask, Map<String, String> options) {
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("type", "choice");
        q.put("instructions", ask);
        q.put("criteria", options);
        return q;
    }

    /** The questions to ask for one request: access always; IDOR when it has an id; the value questions when it has inputs. */
    static LinkedHashMap<String, Object> forRequest(boolean hasIds, boolean hasInputs) {
        LinkedHashMap<String, Object> q = new LinkedHashMap<>();
        q.put("staff_only", noul(
                "Is this a function that only staff or administrators should be able to use?",
                "Admin panel, user management, internal tools, changing roles, or debug pages.",
                "A normal feature for visitors or ordinary users."));
        if (hasIds) {
            q.put("owner", choice("Whose data or object does this request deal with?", new LinkedHashMap<>(Map.of(
                    "one_user", "Something that belongs to one user: their account, order, message, file, chat or settings.",
                    "everyone", "Public content that is the same for every visitor: a product, a blog post, a search, a page.",
                    "nobody", "No stored object: logging in or out, a form page, a health check."))));
            q.put("picks_object", noul(
                    "Does a value sent in this request (path, query or body) choose WHICH stored object or account the server uses?",
                    "Changing that value would make the server use a different record, file or account.",
                    "The values are only text, a filter, a page number, a login name or a quantity."));
            q.put("action", choice("What does this request do to the object?", new LinkedHashMap<>(Map.of(
                    "read", "It only shows or downloads something.",
                    "change", "It creates or updates something.",
                    "delete", "It deletes or cancels something."))));
            q.put("private_data", noul(
                    "Does the response contain, or the request handle, private data?",
                    "Personal details, private messages, account data, or a secret such as a password or key.",
                    "Only public information, or no data."));
        }
        if (hasIds || hasInputs) {
            q.put("db_lookup", noul(
                    "Does the server most likely use a value from this request to search, filter, sort or check records in a database?",
                    "A value selects which rows come back: a category, search word, sort order, record ID, tracking ID or login name.",
                    "The values are a file, a URL, free text to save, a display setting, or are not used for a lookup."));
            q.put("fetches_url", noul(
                    "Does the server most likely connect to an address that comes from this request?",
                    "A value is a URL, host or API path that the server itself calls: a webhook, import, preview, or stock API.",
                    "No address is sent, or the address is only a link or a page the browser goes to next."));
            q.put("runs_command", noul(
                    "Does this request most likely make the server run an operating system tool with a value from the request?",
                    "It offers a system job: ping, DNS lookup, traceroute, convert, compress, back up, or run a script or report tool.",
                    "It is a normal page, search, form or database action."));
            q.put("opens_file", noul(
                    "Does a value in this request most likely name a file or folder that the server opens?",
                    "A value is a file name, path, template name or download name.",
                    "The values are IDs, text or settings that don't name a file."));
            q.put("fills_template", noul(
                    "Does the user send text that the server most likely renders as a template?",
                    "The user writes or edits a template, email layout or message with placeholders such as a name field.",
                    "The text is ordinary content, or there is no text."));
            q.put("sends_browser_on", noul(
                    "Does a value in this request decide which address the browser is sent to next?",
                    "A value such as next, return or redirect holds a page or URL used after this step.",
                    "No value holds the next page."));
            q.put("shown_to_others", noul(
                    "Does this request save text that other people will see on a page later?",
                    "A comment, review, message, name or profile text that is stored and displayed.",
                    "Nothing is saved, or nobody else sees it."));
        }
        return q;
    }

    /** Jev's yes/no question has no separate true/false fields, so fold them into the instructions. */
    static LinkedHashMap<String, Object> fold(LinkedHashMap<String, Object> questions) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        for (var e : questions.entrySet()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> q = new LinkedHashMap<>((Map<String, Object>) e.getValue());
            if ("noul".equals(q.get("type")) && q.get("criteria") instanceof Map<?, ?> c) {
                q.put("instructions", q.get("instructions") + " Answer true if: " + c.get("true_description")
                        + " Answer false if: " + c.get("false_description"));
                q.remove("criteria");
            }
            out.put(e.getKey(), q);
        }
        return out;
    }
}
