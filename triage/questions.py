"""Step 3: "what should I test here?" split into small questions.

Each one asks what the SERVER probably does with the values in the request. None asks "is this vulnerable?":
nobody can know that from one request, only a test can show it.
Code already answered what it can: is there an ID, is a file uploaded, is the body XML, is a value printed back.
"""


def _yes_no(ask: str, yes: str, no: str) -> dict:
    return {"type": "noul", "instructions": ask, "criteria": {"true_description": yes, "false_description": no}}


IDOR = {
    "owner": {
        "type": "choice",
        "instructions": "Whose data or object does this request deal with?",
        "criteria": {
            "one_user": "Something that belongs to one user: their account, order, message, file, chat or settings.",
            "everyone": "Public content that is the same for every visitor: a product, a blog post, a search, a page.",
            "nobody": "No stored object: logging in or out, a form page, a health check.",
        },
    },
    "picks_object": _yes_no(
        "Does a value sent in this request (in the path, query or body) choose WHICH stored object or account the server uses?",
        "Changing that value would make the server use a different record, file or account.",
        "The values are only text, a filter, a page number, a login name or a quantity."),
    "action": {
        "type": "choice",
        "instructions": "What does this request do to the object?",
        "criteria": {
            "read": "It only shows or downloads something.",
            "change": "It creates or updates something.",
            "delete": "It deletes or cancels something.",
        },
    },
    "private_data": _yes_no(
        "Does the response contain, or the request handle, private data?",
        "Personal details, private messages, account data, or a secret such as a password or key.",
        "Only public information, or no data."),
}

VALUES = {
    "db_lookup": _yes_no(
        "Does the server most likely use a value from this request to search, filter, sort or check records in a database?",
        "A value selects which rows come back: a category, search word, sort order, record ID, tracking ID or login name.",
        "The values are a file, a URL, free text to save, a display setting, or are not used for a lookup."),
    "fetches_url": _yes_no(
        "Does the server most likely connect to an address that comes from this request?",
        "A value is a URL, host or API path that the server itself calls: a webhook, import, preview, or stock API.",
        "No address is sent, or the address is only a link or a page the browser goes to next."),
    "runs_command": _yes_no(
        "Does this request most likely make the server run an operating system tool with a value from the request?",
        "It offers a system job: ping, DNS lookup, traceroute, convert, compress, back up, or run a script or report tool.",
        "It is a normal page, search, form or database action."),
    "opens_file": _yes_no(
        "Does a value in this request most likely name a file or folder that the server opens?",
        "A value is a file name, path, template name or download name.",
        "The values are IDs, text or settings that don't name a file."),
    "fills_template": _yes_no(
        "Does the user send text that the server most likely renders as a template?",
        "The user writes or edits a template, email layout or message with placeholders such as a name field.",
        "The text is ordinary content, or there is no text."),
    "sends_browser_on": _yes_no(
        "Does a value in this request decide which address the browser is sent to next?",
        "A value such as next, return or redirect holds a page or URL used after this step.",
        "No value holds the next page."),
    "shown_to_others": _yes_no(
        "Does this request save text that other people will see on a page later?",
        "A comment, review, message, name or profile text that is stored and displayed.",
        "Nothing is saved, or nobody else sees it."),
}

ACCESS = {
    "staff_only": _yes_no(
        "Is this a function that only staff or administrators should be able to use?",
        "Admin panel, user management, internal tools, changing roles, or debug pages.",
        "A normal feature for visitors or ordinary users."),
}
