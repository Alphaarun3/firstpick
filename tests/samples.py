"""Made-up requests for a made-up shop, with the answer a tester would give. Development only:
not a benchmark and not an accuracy claim."""
LOGIN = "Cookie: session=SECRETCOOKIE123\n"


def req(line, body="", login=True, ctype="application/x-www-form-urlencoded"):
    return f"{line} HTTP/1.1\nHost: shop.example\n{LOGIN if login else ''}" + (f"Content-Type: {ctype}\n" if body else "") + f"\n{body}"


def ok(text, status="200 OK"):
    return f"HTTP/1.1 {status}\nContent-Type: text/html\n\n{text}"


J = "application/json"
SAMPLES = [
    # name, request, response, the bug types a tester would try first (None = a copy)
    ("order page", req("GET /orders/1042"), ok("<h1>Order 1042</h1>Ravi, 12 Lake Road, ravi@example.com. Total 899"), {"IDOR"}),
    ("invoice file", req("GET /invoices/77.pdf"), ok("Invoice 77. Bill to: Meena, 4 Temple Street"), {"IDOR", "Path traversal"}),
    ("profile by name", req("GET /profile?user=meena"), ok("<h1>Your profile</h1> Email: meena@example.com Phone: 9000000012"), {"IDOR", "SQL injection"}),
    ("address, random id", req("GET /api/addresses/3f2b8c1e-5d4a-4f6b-9c7d-1a2b3c4d5e6f"), ok('{"name":"Ravi","street":"12 Lake Road","phone":"9000000011"}'), {"IDOR"}),
    ("change email", req("POST /api/account/email", '{"accountId": 311, "email": "new@example.com"}', ctype=J), ok('{"ok":true}'), {"IDOR"}),
    ("cancel order", req("POST /orders/cancel", "orderId=1042&csrf=abc123abc123"), ok("Order cancelled"), {"IDOR"}),
    ("delete card", req("DELETE /api/cards/58"), ok("", "204 No Content"), {"IDOR"}),
    ("support message", req("GET /support/messages?thread=204"), ok("You: my parcel is late. Agent: sorry about that, checking your order"), {"IDOR"}),
    ("product page", req("GET /product?productId=7"), ok("<h1>Blue kettle</h1> 1299 rupees. Add to cart. Reviews (14)"), {"SQL injection"}),
    ("blog post", req("GET /post?postId=3"), ok("<h1>Five tea recipes</h1> Comments (4)"), {"SQL injection"}),
    ("category filter", req("GET /filter?category=Kitchen"), ok("Kitchen: 12 products"), {"SQL injection"}),
    ("search", req("GET /search?q=kettle&page=2"), ok("24 results for kettle"), {"SQL injection"}),
    ("login", req("POST /login", "username=ravi&password=hunter2hunter2&csrf=zz11zz11", login=False), ok("", "302 Found"), {"SQL injection"}),
    ("stock check", req("POST /product/stock", "productId=7&storeId=2"), ok("341 units"), {"SQL injection"}),
    ("language", req("POST /settings/language", "lang=ta"), ok("Saved"), set()),
    ("home", req("GET /"), ok("Welcome"), set()),
    ("script", req("GET /static/app.41.js"), ok("var a=1"), set()),
    ("stock API by URL", req("POST /product/stock-live", "stockApi=http%3A%2F%2Fstock.internal.example%3A8080%2Fcheck%3FproductId%3D7"), ok("341"), {"SSRF"}),
    ("webhook", req("POST /api/webhooks", '{"event":"order.paid","callbackUrl":"https://hooks.partner.example/in"}', ctype=J), ok('{"id":9,"status":"test ping sent"}'), {"SSRF"}),
    ("network check", req("POST /tools/ping", "host=10.0.0.5"), ok("PING 10.0.0.5: 4 packets sent, 4 received"), {"Command injection"}),
    ("image by name", req("GET /image?filename=kettle-21.jpg"), ok("JFIF"), {"Path traversal"}),
    ("manual download", req("GET /download?file=guides/setup.pdf"), ok("PDF"), {"Path traversal"}),
    ("email template", req("POST /marketing/template", "template=Hello+%7Bname%7D%2C+your+order+is+ready"), ok("Preview: Hello Ravi, your order is ready"), {"Template injection (SSTI)"}),
    ("after login", req("GET /login?next=/my-account"), ok("<form>Log in</form>"), {"Open redirect"}),
    ("post comment", req("POST /post/comment", "postId=3&comment=Great+recipe&name=Ravi"), ok("Thank you for your comment"), {"XSS (stored)"}),
    ("search echo", req("GET /find?term=teapot"), ok("<h1>0 results for teapot</h1>"), {"XSS (reflected)", "SQL injection"}),
    ("avatar", "POST /account/avatar HTTP/1.1\nHost: shop.example\nCookie: session=SECRETCOOKIE123\nContent-Type: multipart/form-data; boundary=x\n\n--x\nContent-Disposition: form-data; name=\"avatar\"; filename=\"me.png\"\nContent-Type: image/png\n\nPNG\n--x--", ok("Saved"), {"File upload"}),
    ("XML stock", req("POST /stock.xml", "<stockCheck><productId>7</productId></stockCheck>", ctype="application/xml"), ok("341"), {"XXE", "SQL injection"}),
    ("admin users", req("GET /admin/users"), ok("Users: ravi, meena. Delete"), {"Broken access control"}),
    ("contact page", req("GET /contact"), ok("Call us"), set()),
    ("tracking cookie", "GET /offers HTTP/1.1\nHost: shop.example\nCookie: session=SECRETCOOKIE123; TrackingId=abc\n\n", ok("Offers"), {"SQL injection"}),
    ("order page again", req("GET /orders/1043"), ok("<h1>Order 1043</h1>"), None),
]


def items():
    return [{"id": i, "host": "shop.example", "request": q, "response": s} for i, (_, q, s, _w) in enumerate(SAMPLES)]
