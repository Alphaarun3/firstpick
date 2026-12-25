"""Builds the FirstPick redesign mockups as HTML (one per screen). Render to PNG with headless Chrome.
Every element maps to a plain Swing component (JTree, JTable with renderers, JTabbedPane, JButton, JTextArea)."""
from pathlib import Path

OUT = Path(__file__).parent

CSS = """
*{box-sizing:border-box;margin:0;padding:0}
body{width:1600px;height:1000px;font:13px/1.35 "Inter","Segoe UI",system-ui,sans-serif;color:#1f2328;background:#eef0f3;overflow:hidden}
.app{display:grid;grid-template-rows:52px 30px 1fr 28px;height:1000px}
.mono{font-family:"JetBrains Mono","DejaVu Sans Mono",monospace;font-size:12px}
/* header */
.hdr{display:flex;align-items:center;gap:14px;padding:0 16px;background:#fff;border-bottom:1px solid #d8dce1}
.brand{font-weight:700;font-size:16px;letter-spacing:-.2px;display:flex;align-items:center;gap:8px}
.logo{width:22px;height:22px;border-radius:6px;background:#e8601c;color:#fff;font-size:13px;display:grid;place-items:center}
.sep{width:1px;height:26px;background:#e1e4e8}
.field{display:flex;flex-direction:column;gap:1px}
.field label{font-size:12px;color:#6a737d;text-transform:uppercase;letter-spacing:.4px}
.select{display:inline-flex;align-items:center;gap:6px;border:1px solid #cfd4da;border-radius:6px;padding:3px 8px;background:#fff;font-size:12.5px;min-width:120px;justify-content:space-between}
.select:after{content:"\\25BE";color:#6a737d;font-size:10px}
.btn{display:inline-flex;align-items:center;gap:6px;border:1px solid #cfd4da;border-radius:6px;padding:5px 11px;background:#fff;font-size:12.5px;font-weight:500;white-space:nowrap}
.btn.primary{background:#e8601c;border-color:#d4540f;color:#fff;font-weight:600;padding:7px 14px}
.btn.ghost{border-color:transparent;background:transparent}
.btn.small{padding:3px 9px;font-size:12px}
.btn.pass{border-color:#8ccf9b;color:#1e7b34;background:#f0faf2}
.btn.fail{border-color:#f0a3a3;color:#b42318;background:#fff4f4}
.spacer{flex:1}
.kbd{font-size:11.5px;border:1px solid #cfd4da;border-bottom-width:2px;border-radius:4px;padding:0 4px;color:#57606a;margin-left:4px;font-weight:500;background:#fafbfc}
.btn.primary .kbd{background:transparent;color:#fff;border-color:rgba(255,255,255,.6)}
tr.focus td{outline:none}
tr.focus{outline:2px solid #1f6feb;outline-offset:-2px}
.saved{display:flex;align-items:center;gap:6px;color:#57606a;font-size:12px}
.dot{width:8px;height:8px;border-radius:50%;display:inline-block}
/* privacy strip */
.strip{display:flex;align-items:center;gap:8px;padding:0 16px;background:#fff8e6;border-bottom:1px solid #f1e0b0;color:#7a5a00;font-size:12px}
/* body */
.body{display:grid;grid-template-columns:290px 1fr;min-height:0}
.side{background:#fff;border-right:1px solid #d8dce1;display:flex;flex-direction:column;min-height:0}
.side h3{font-size:12px;text-transform:uppercase;letter-spacing:.5px;color:#6a737d;padding:12px 14px 6px}
.search{margin:0 12px 8px;border:1px solid #cfd4da;border-radius:6px;padding:5px 9px;color:#656d76;font-size:12.5px}
.tree{flex:1;overflow:hidden;padding:0 6px}
.node{display:flex;align-items:center;gap:6px;padding:4px 8px;border-radius:6px;white-space:nowrap}
.node .tw{width:10px;color:#8b949e;font-size:10px}
.node .name{flex:1;overflow:hidden;text-overflow:ellipsis}
.node .cnt{color:#6a737d;font-size:12px}
.node.sel{background:#fde9dd;box-shadow:inset 3px 0 0 #e8601c;font-weight:600}
.node.leaf{padding-left:26px;font-size:12px;gap:6px}
.node.muted{color:#656d76}
.badge{font-size:12px;font-weight:700;border-radius:9px;padding:1px 6px;color:#fff;background:#d9480f}
.prog{font-size:12px;color:#1e7b34;background:#e8f6ec;border-radius:9px;padding:1px 6px;font-weight:600}
.legend{border-top:1px solid #eceff2;padding:10px 14px;display:grid;grid-template-columns:1fr 1fr;gap:5px 10px;font-size:12px;color:#57606a}
.main{display:grid;grid-template-rows:auto auto 1fr;min-height:0}
.fhead{display:flex;align-items:center;gap:14px;padding:12px 18px 10px;background:#fff;border-bottom:1px solid #e3e6ea}
.fhead h2{font-size:18px;font-weight:700}
.fhead .meta{color:#57606a;font-size:12.5px}
.tabs{display:flex;gap:2px;padding:0 18px;background:#fff;border-bottom:1px solid #d8dce1}
.tab{padding:9px 14px;font-weight:500;color:#57606a;border-bottom:2px solid transparent;display:flex;gap:6px;align-items:center}
.tab.on{color:#1f2328;border-bottom-color:#e8601c;font-weight:600}
.tab .n{font-size:12px;background:#eef0f3;border-radius:9px;padding:0 6px;color:#57606a}
.work{display:grid;grid-template-rows:1fr 6px 1fr;min-height:0}
.pane{background:#fff;min-height:0;display:flex;flex-direction:column}
.filters{display:flex;align-items:center;gap:8px;padding:8px 18px;border-bottom:1px solid #eceff2}
.chip{display:inline-flex;align-items:center;gap:6px;border:1px solid #d5d9de;border-radius:14px;padding:3px 10px;font-size:12px;background:#fff}
.chip.on{background:#1f2328;border-color:#1f2328;color:#fff}
.grip{background:#e9ecef;border-top:1px solid #d8dce1;border-bottom:1px solid #d8dce1}
table{border-collapse:collapse;width:100%}
th{font-size:12px;text-transform:uppercase;letter-spacing:.4px;color:#6a737d;text-align:left;font-weight:600;padding:7px 12px;border-bottom:1px solid #e3e6ea;background:#fafbfc}
td{padding:7px 12px;border-bottom:1px solid #f0f2f4;white-space:nowrap;vertical-align:middle}
tr.sel td{background:#fff3ec}
tr.sel td:first-child{box-shadow:inset 3px 0 0 #e8601c}
.pill{display:inline-block;font-size:12px;font-weight:700;letter-spacing:.3px;border-radius:4px;padding:2px 7px}
.p-now{background:#fde3d6;color:#b93d06}.p-hand{background:#f1e3f7;color:#7d2ba0}.p-later{background:#fbf1d0;color:#8a6a00}.p-skip{background:#eef0f3;color:#6a737d}
.s-todo{background:#eef0f3;color:#424a53}.s-pass{background:#dcf3e2;color:#1e7b34}.s-fail{background:#fde2e1;color:#b42318}.s-na{background:#eef0f3;color:#57606a}
.r-high{color:#c2410c;font-weight:700}.r-med{color:#8a6a00;font-weight:600}.r-low{color:#656d76;font-weight:600}
.meth{font-weight:700;font-size:12px;width:44px;display:inline-block}
.tag{display:inline-block;font-size:12px;border:1px solid #d5d9de;border-radius:4px;padding:1px 6px;margin-right:4px;background:#fafbfc}
.bar{display:inline-flex;align-items:center;gap:8px}
.bar i{display:inline-block;width:70px;height:6px;border-radius:3px;background:#eceff2;position:relative;overflow:hidden}
.bar i b{position:absolute;left:0;top:0;bottom:0;background:#e8601c;border-radius:3px}
.muted{color:#656d76}
.insp-h{display:flex;align-items:center;gap:10px;padding:9px 18px;border-bottom:1px solid #e3e6ea}
.insp-h .title{font-weight:600}
.itabs{display:flex;gap:2px;padding:0 18px;border-bottom:1px solid #e3e6ea;background:#fafbfc}
.itab{padding:7px 12px;font-size:12.5px;color:#57606a;border-bottom:2px solid transparent}
.itab.on{color:#1f2328;border-bottom-color:#e8601c;font-weight:600;background:#fff}
.rr{flex:1;display:grid;grid-template-columns:1fr 1fr;min-height:0}
.ed{border-right:1px solid #e3e6ea;display:flex;flex-direction:column;min-height:0}
.ed .eh{display:flex;gap:12px;padding:6px 12px;font-size:12px;color:#57606a;border-bottom:1px solid #f0f2f4}
.ed .eh b{color:#1f2328}
.ed pre{padding:8px 12px;line-height:1.5;overflow:hidden;white-space:pre}
.k{color:#0550ae}.v{color:#1f2328}.s{color:#0a7d3e}.n{color:#953800}
.status{display:flex;align-items:center;gap:10px;padding:0 16px;background:#fff;border-top:1px solid #d8dce1;font-size:12px;color:#57606a}
.mark{position:absolute;width:22px;height:22px;border-radius:50%;background:#1f6feb;color:#fff;font-weight:700;font-size:12px;display:grid;place-items:center;box-shadow:0 0 0 3px rgba(31,111,235,.25);z-index:9}
.progress{display:flex;align-items:center;gap:10px;padding:8px 18px;border-bottom:1px solid #eceff2;font-size:12px;color:#57606a}
.seg{display:flex;width:260px;height:8px;border-radius:4px;overflow:hidden;background:#eceff2}
.case{flex:1;display:grid;grid-template-columns:1.1fr .9fr;gap:0;min-height:0}
.case .col{padding:12px 18px;overflow:hidden}
.case .col+.col{border-left:1px solid #e3e6ea;background:#fcfcfd}
.case h4{font-size:12px;text-transform:uppercase;letter-spacing:.5px;color:#6a737d;margin:10px 0 5px}
.case h4:first-child{margin-top:0}
.step{display:flex;gap:8px;align-items:flex-start;margin:4px 0}
.box{width:14px;height:14px;border:1.5px solid #9aa3ad;border-radius:3px;margin-top:2px;flex:none}
.box.done{background:#1e7b34;border-color:#1e7b34}
.note{border:1px solid #cfd4da;border-radius:6px;padding:8px 10px;min-height:64px;background:#fff;color:#1f2328}
.uses{display:flex;align-items:center;gap:8px;padding:6px 8px;border:1px solid #e3e6ea;border-radius:6px;background:#fff;margin:4px 0}
"""


DARK = """
body.dark{background:#1e1f22;color:#dfe1e5}
.dark .hdr,.dark .side,.dark .fhead,.dark .tabs,.dark .pane,.dark .status{background:#2b2d30;border-color:#3c3f44;color:#dfe1e5}
.dark .sep{background:#3c3f44}
.dark .field label,.dark .side h3,.dark th,.dark .case h4{color:#a0a6ad}
.dark .select,.dark .btn,.dark .search,.dark .chip,.dark .note,.dark .uses{background:#1e1f22;border-color:#4a4e54;color:#dfe1e5}
.dark .btn.primary{background:#e8601c;border-color:#e8601c;color:#fff}
.dark .btn.pass{background:#1b3324;border-color:#2f6b40;color:#7ee2a0}
.dark .btn.fail{background:#3a1d1d;border-color:#7a2e2e;color:#ff9b95}
.dark .kbd{background:#2b2d30;border-color:#4a4e54;color:#a0a6ad}
.dark .strip{background:#3a3220;border-color:#5a4a20;color:#f0d27a}
.dark .strip svg path,.dark .strip svg line{stroke:#f0d27a}.dark .strip svg circle{fill:#f0d27a}
.dark .saved,.dark .fhead .meta,.dark .tab,.dark .itab,.dark .ed .eh,.dark .progress,.dark .legend,.dark .status,.dark .node .cnt{color:#a0a6ad}
.dark .tab.on,.dark .itab.on,.dark .ed .eh b,.dark .progress b{color:#f2f3f5!important}
.dark .tab .n{background:#3c3f44;color:#c9ccd1}
.dark .node.sel{background:#4a2c1c}
.dark .node.leaf[style]{background:#3a2a20!important}
.dark .muted,.dark .node.muted{color:#a0a6ad}
.dark .chip.on{background:#dfe1e5;color:#1e1f22;border-color:#dfe1e5}
.dark .grip{background:#232427;border-color:#3c3f44}
.dark th{background:#26282b;border-color:#3c3f44}
.dark td{border-color:#34363a}
.dark tr.sel td{background:#3a2a20}
.dark .itabs{background:#26282b;border-color:#3c3f44}
.dark .itab.on{background:#2b2d30}
.dark .insp-h,.dark .ed,.dark .ed .eh,.dark .filters,.dark .progress,.dark .legend{border-color:#3c3f44}
.dark .case .col+.col{background:#26282b;border-color:#3c3f44}
.dark .tag{background:#26282b;border-color:#4a4e54;color:#dfe1e5}
.dark .bar i,.dark .seg{background:#3c3f44}
.dark .p-now{background:#5a2a14;color:#ffb38a}.dark .p-hand{background:#43234f;color:#e3a8f5}
.dark .p-later{background:#4a3d10;color:#f0d27a}.dark .p-skip{background:#3c3f44;color:#c9ccd1}
.dark .s-todo{background:#3c3f44;color:#dfe1e5}.dark .s-pass{background:#1b3a25;color:#7ee2a0}
.dark .s-fail{background:#4a1f1f;color:#ff9b95}.dark .s-na{background:#34363a;color:#c9ccd1}
.dark .r-high{color:#ff9a66}.dark .r-med{color:#f0d27a}.dark .r-low{color:#a0a6ad}
.dark .prog{background:#1b3a25;color:#7ee2a0}
.dark .k{color:#79b8ff}.dark .s{color:#85e89d}.dark .n{color:#ffab70}.dark .v{color:#dfe1e5}
.dark .meth[style*="0a7d3e"]{color:#7ee2a0!important}.dark .meth[style*="0550ae"]{color:#79b8ff!important}.dark .meth[style*="8a6a00"]{color:#f0d27a!important}
.dark .box{border-color:#7a828b}.dark .box.done{background:#2da44e;border-color:#2da44e}
.dark .case div,.dark .step span{color:#dfe1e5}
.dark .case .muted{color:#a0a6ad}
.dark .note span[style]{border-color:#dfe1e5!important}
.dark svg circle[stroke],.dark svg line[stroke]{stroke:#a0a6ad}
"""

HEADER = """
<div class="hdr">
  <div class="brand"><span class="logo">F</span>FirstPick</div>
  <div class="sep"></div>
  <div class="field"><label>Target</label><span class="select">127.0.0.1:3000 &middot; in scope</span></div>
  <div class="field"><label>Decision model</label><span class="select">jev</span></div>
  <div class="field"><label>Text model</label><span class="select">deepseek-chat</span></div>
  <span class="btn primary">&#9654;&nbsp; Rank proxy history<span class="kbd">Ctrl+Enter</span></span>
  <div class="spacer"></div>
  <span class="saved"><span class="dot" style="background:#2da44e"></span>Saved 14:02 &middot; 52 requests &middot; 8 test cases</span>
  <span class="btn">Assessment &#9662;</span>
</div>
<div class="strip"><svg width="14" height="14" viewBox="0 0 16 16" style="vertical-align:-2px"><path d="M8 1.5 15 14H1z" fill="none" stroke="#7a5a00" stroke-width="1.5"/><line x1="8" y1="6" x2="8" y2="10" stroke="#7a5a00" stroke-width="1.6"/><circle cx="8" cy="12" r=".9" fill="#7a5a00"/></svg>&nbsp; jev and deepseek-chat are hosted: cleaned requests leave this machine. Use on labs and targets you may test. <span class="spacer"></span><span style="text-decoration:underline">Hide</span></div>
"""

SIDE = """
<div class="side">
  <h3>Features</h3>
  <div class="search"><svg width="13" height="13" viewBox="0 0 16 16" style="vertical-align:-2px"><circle cx="7" cy="7" r="5" fill="none" stroke="#656d76" stroke-width="1.8"/><line x1="11" y1="11" x2="15" y2="15" stroke="#656d76" stroke-width="1.8"/></svg>&nbsp; Filter endpoints</div>
  <div class="tree">
    <div class="node"><span class="tw">&#9662;</span><span class="name">All features</span><span class="cnt">52</span></div>
    <div class="node"><span class="tw">&#9656;</span><span class="name">Login &amp; signup</span><span class="badge">2</span><span class="cnt">6</span></div>
    <div class="node"><span class="tw">&#9656;</span><span class="name">Change password</span><span class="badge">1</span><span class="cnt">1</span></div>
    <div class="node sel"><span class="tw">&#9662;</span><span class="name">Cart</span><span class="prog">3/8</span><span class="badge">2</span><span class="cnt">5</span></div>
    <div class="node leaf"><span class="pill p-now" style="font-size:12px;padding:0 5px">NOW</span> POST /api/BasketItems</div>
    <div class="node leaf" style="background:#fff3ec"><span class="pill p-now" style="font-size:12px;padding:0 5px">NOW</span> PUT /api/BasketItems/7</div>
    <div class="node leaf"><span class="pill p-hand" style="font-size:12px;padding:0 5px">HAND</span> GET /rest/basket/6</div>
    <div class="node leaf"><span class="pill p-later" style="font-size:12px;padding:0 5px">LATER</span> POST /rest/basket/6/ch&hellip;</div>
    <div class="node leaf muted"><span class="pill p-skip" style="font-size:12px;padding:0 5px">SKIP</span> GET /api/Quantitys</div>
    <div class="node"><span class="tw">&#9656;</span><span class="name">Transfer &amp; payments</span><span class="badge">1</span><span class="cnt">3</span></div>
    <div class="node"><span class="tw">&#9656;</span><span class="name">Transactions &amp; orders</span><span class="cnt">4</span></div>
    <div class="node"><span class="tw">&#9656;</span><span class="name">Profile &amp; account</span><span class="badge">2</span><span class="prog">0/6</span><span class="cnt">7</span></div>
    <div class="node"><span class="tw">&#9656;</span><span class="name">Messages &amp; reviews</span><span class="badge">1</span><span class="cnt">4</span></div>
    <div class="node"><span class="tw">&#9656;</span><span class="name">Products &amp; search</span><span class="cnt">8</span></div>
    <div class="node"><span class="tw">&#9656;</span><span class="name">Admin</span><span class="cnt">2</span></div>
    <div class="node"><span class="tw">&#9656;</span><span class="name">Other</span><span class="cnt">4</span></div>
    <div class="node muted"><span class="tw">&#9656;</span><span class="name">Static files</span><span class="cnt">23</span></div>
  </div>
  <div class="legend">
    <span><span class="badge">2</span>&nbsp; test now</span><span><span class="prog">3/8</span>&nbsp; cases done</span>
    <span><span class="dot" style="background:#d9480f"></span>&nbsp;Test now</span><span><span class="dot" style="background:#9c36b5"></span>&nbsp;Check by hand</span>
    <span><span class="dot" style="background:#b08900"></span>&nbsp;Later</span><span><span class="dot" style="background:#adb5bd"></span>&nbsp;Skip</span>
  </div>
</div>
"""

FHEAD = """
<div class="fhead">
  <div><h2>Cart</h2><div class="meta">5 endpoints &middot; 2 test now &middot; basket and cart items, coupons</div></div>
  <div class="spacer"></div>
  <span class="btn">&#10022;&nbsp; Generate test cases for Cart</span>
</div>
"""

REQ_TABLE = """
<div class="filters">
  <span class="search" style="margin:0;width:240px"><svg width="13" height="13" viewBox="0 0 16 16" style="vertical-align:-2px"><circle cx="7" cy="7" r="5" fill="none" stroke="#656d76" stroke-width="1.8"/><line x1="11" y1="11" x2="15" y2="15" stroke="#656d76" stroke-width="1.8"/></svg>&nbsp; Search path</span>
  <span class="chip on">Test now 2</span><span class="chip">Check by hand 1</span><span class="chip">Later 1</span><span class="chip">Skip 1</span>
  <span class="spacer"></span>
  <span class="field" style="flex-direction:row;align-items:center;gap:6px"><span class="muted" style="font-size:12px">Bug type</span><span class="select">All</span></span>
</div>
<table>
  <tr><th style="width:120px">Priority</th><th style="width:60px">Method</th><th>Path</th><th>Test for</th><th style="width:140px">Score</th><th style="width:60px">Copies</th></tr>
  <tr><td><span class="pill p-now">TEST NOW</span></td><td><span class="meth" style="color:#0a7d3e">POST</span></td><td class="mono">/api/BasketItems</td><td><span class="tag">IDOR</span><span class="tag">Mass assignment</span></td><td><span class="bar"><i><b style="width:86%"></b></i>0.86</span></td><td class="muted">&mdash;</td></tr>
  <tr class="sel focus"><td><span class="pill p-now">TEST NOW</span></td><td><span class="meth" style="color:#8a6a00">PUT</span></td><td class="mono">/api/BasketItems/7</td><td><span class="tag">IDOR</span><span class="tag">Price tampering</span></td><td><span class="bar"><i><b style="width:81%"></b></i>0.81</span></td><td class="muted">+2</td></tr>
  <tr><td><span class="pill p-hand">CHECK BY HAND</span></td><td><span class="meth" style="color:#0550ae">GET</span></td><td class="mono">/rest/basket/6</td><td><span class="tag">IDOR</span></td><td><span class="bar"><i><b style="width:64%"></b></i>0.64</span></td><td class="muted">+4</td></tr>
  <tr><td><span class="pill p-later">LATER</span></td><td><span class="meth" style="color:#0a7d3e">POST</span></td><td class="mono">/rest/basket/6/checkout</td><td><span class="tag">Business logic</span></td><td><span class="bar"><i><b style="width:41%"></b></i>0.41</span></td><td class="muted">&mdash;</td></tr>
  <tr><td><span class="pill p-skip">SKIP</span></td><td><span class="meth" style="color:#0550ae">GET</span></td><td class="mono muted">/api/Quantitys</td><td class="muted">no value to test</td><td class="muted">&mdash;</td><td class="muted">&mdash;</td></tr>
</table>
"""

REQ_INSPECTOR = """
<div class="insp-h">
  <span class="pill p-now">TEST NOW</span><span class="title mono">PUT /api/BasketItems/7</span><span class="muted">127.0.0.1:3000</span>
  <span class="spacer"></span>
  <span class="btn small">Send to Repeater<span class="kbd">Ctrl+R</span></span>
  <span class="btn small">&#10022;&nbsp; Suggest payloads for IDOR &#9662;</span>
</div>
<div class="itabs"><span class="itab">AI notes</span><span class="itab on">Request / Response</span><span class="itab">Payloads (5)</span></div>
<div class="rr">
  <div class="ed"><div class="eh"><b>Request</b><span>Pretty</span><span>Raw</span><span>Hex</span></div>
<pre class="mono"><span class="k">PUT</span> /api/BasketItems/7 HTTP/1.1
<span class="k">Host:</span> 127.0.0.1:3000
<span class="k">Authorization:</span> Bearer eyJ0eXAiOi&hellip;
<span class="k">Content-Type:</span> application/json
<span class="k">Cookie:</span> language=en; token=eyJ0eXAi&hellip;

{
  <span class="s">"quantity"</span>: <span class="n">2</span>
}</pre></div>
  <div class="ed"><div class="eh"><b>Response</b><span>Pretty</span><span>Raw</span><span>Render</span><span class="spacer"></span><span>200 OK &middot; 41 ms</span></div>
<pre class="mono"><span class="k">HTTP/1.1</span> 200 OK
<span class="k">Content-Type:</span> application/json; charset=utf-8
<span class="k">Content-Length:</span> 168

{
  <span class="s">"status"</span>: <span class="s">"success"</span>,
  <span class="s">"data"</span>: {
    <span class="s">"id"</span>: <span class="n">7</span>, <span class="s">"BasketId"</span>: <span class="n">6</span>,
    <span class="s">"ProductId"</span>: <span class="n">24</span>, <span class="s">"quantity"</span>: <span class="n">2</span>
  }
}</pre></div>
</div>
"""

CASE_TABLE = """
<div class="progress">
  <b style="color:#1f2328">3 of 8 done</b>
  <span class="seg"><span style="width:12.5%;background:#2da44e"></span><span style="width:12.5%;background:#d1242f"></span><span style="width:12.5%;background:#adb5bd"></span></span>
  <span><span class="dot" style="background:#2da44e"></span> 1 pass</span><span><span class="dot" style="background:#d1242f"></span> 1 fail</span><span><span class="dot" style="background:#adb5bd"></span> 1 not applicable</span>
  <span class="spacer"></span>
  <span class="chip on">All</span><span class="chip">To do 5</span><span class="chip">Fail 1</span>
</div>
<table>
  <tr><th style="width:130px">Status</th><th style="width:36px">#</th><th>Test case</th><th style="width:80px">Risk</th><th>Uses</th><th>Notes</th></tr>
  <tr><td><span class="pill s-fail">FAIL &#9662;</span></td><td class="muted">1</td><td>Negative quantity lowers the basket total</td><td class="r-high">HIGH</td><td class="mono">PUT /api/BasketItems/7</td><td>qty -1 accepted, total went negative</td></tr>
  <tr class="sel focus"><td><span class="pill s-todo">TO DO &#9662;</span></td><td class="muted">2</td><td>Add an item to another user&rsquo;s basket</td><td class="r-high">HIGH</td><td class="mono">POST /api/BasketItems</td><td class="muted">&mdash;</td></tr>
  <tr><td><span class="pill s-pass">PASS &#9662;</span></td><td class="muted">3</td><td>Reuse a coupon after checkout</td><td class="r-med">MEDIUM</td><td class="mono">PUT /rest/basket/6/coupon/&hellip;</td><td>rejected with 404</td></tr>
  <tr><td><span class="pill s-todo">TO DO &#9662;</span></td><td class="muted">4</td><td>Change the price in the request body</td><td class="r-high">HIGH</td><td class="mono">PUT /api/BasketItems/7</td><td class="muted">&mdash;</td></tr>
  <tr><td><span class="pill s-na">N/A &#9662;</span></td><td class="muted">5</td><td>Check out with an empty basket</td><td class="r-low">LOW</td><td class="mono">POST /rest/basket/6/checkout</td><td>no empty-basket state in app</td></tr>
  <tr><td><span class="pill s-todo">TO DO &#9662;</span></td><td class="muted">6</td><td>Race two checkouts on one basket</td><td class="r-med">MEDIUM</td><td class="mono">POST /rest/basket/6/checkout</td><td class="muted">&mdash;</td></tr>
  <tr><td><span class="pill s-todo">TO DO &#9662;</span></td><td class="muted">7</td><td>Apply a coupon from another basket</td><td class="r-med">MEDIUM</td><td class="mono">PUT /rest/basket/6/coupon/&hellip;</td><td class="muted">&mdash;</td></tr>
  <tr><td><span class="pill s-todo">TO DO &#9662;</span></td><td class="muted">8</td><td>Delete an item from another user&rsquo;s basket</td><td class="r-high">HIGH</td><td class="mono">DELETE /api/BasketItems/{id}</td><td class="muted">&mdash;</td></tr>
</table>
"""

CASE_INSPECTOR = """
<div class="insp-h">
  <span class="pill s-todo">TO DO</span><span class="title">#2 &nbsp;Add an item to another user&rsquo;s basket</span><span class="r-high" style="font-size:12px">HIGH RISK</span>
  <span class="spacer"></span>
  <span class="btn small pass">&#10003; Pass<span class="kbd">P</span></span><span class="btn small fail">&#10007; Fail<span class="kbd">F</span></span><span class="btn small">N/A<span class="kbd">N</span></span>
  <span class="sep"></span>
  <span class="btn small">Send to Repeater<span class="kbd">Ctrl+R</span></span>
</div>
<div class="itabs"><span class="itab on">Test case</span><span class="itab">Request / Response</span></div>
<div class="case">
  <div class="col">
    <h4>Idea</h4>
    <div>The basket id is sent in the body. Check the server ties it to your session and not to the value you send.</div>
    <h4>Steps</h4>
    <div class="step"><span class="box done"></span><span>Log in as test user A and note A&rsquo;s BasketId (6).</span></div>
    <div class="step"><span class="box done"></span><span>Log in as test user B in another browser and note B&rsquo;s BasketId.</span></div>
    <div class="step"><span class="box"></span><span>As A, send <span class="mono">POST /api/BasketItems</span> with B&rsquo;s BasketId.</span></div>
    <div class="step"><span class="box"></span><span>As B, reload the basket and look for A&rsquo;s item.</span></div>
    <h4>A secure app</h4>
    <div>Rejects the request (401/403) or adds the item to A&rsquo;s own basket. B&rsquo;s basket is unchanged.</div>
  </div>
  <div class="col">
    <h4>Your notes</h4>
    <div class="note">B&rsquo;s BasketId is 7. Trying step 3 next&hellip;<span style="border-left:1.5px solid #1f2328;margin-left:1px"></span></div>
    <h4>Requests it uses</h4>
    <div class="uses"><span class="meth" style="color:#0a7d3e">POST</span><span class="mono" style="flex:1">/api/BasketItems</span><span class="btn small">View</span><span class="btn small">Repeater</span></div>
    <h4>How Cart works</h4>
    <div class="muted">Items are added with POST /api/BasketItems, changed with PUT /api/BasketItems/{id}, and paid for with POST /rest/basket/{id}/checkout. Coupons apply per basket.</div>
    <div class="muted" style="margin-top:10px;font-size:12px">From deepseek-chat, 25 Dec 14:01. AI-generated: check it before you rely on it.</div>
  </div>
</div>
"""

def screen(tab, table, inspector, status, marks, theme=""):
    req_on, case_on = ("on", "") if tab == "req" else ("", "on")
    return f"""<!DOCTYPE html><html><head><meta charset="utf-8"><style>{CSS}{DARK}</style></head><body class="{theme}">
<div class="app">{HEADER}
<div class="body">{SIDE}
  <div class="main">{FHEAD}
    <div class="tabs"><span class="tab {req_on}">Requests <span class="n">5</span></span><span class="tab {case_on}">Test cases <span class="n">5 to do / 8</span></span></div>
    <div class="work"><div class="pane">{table}</div><div class="grip"></div><div class="pane">{inspector}</div></div>
  </div>
</div>
<div class="status">{status}</div>
</div>{marks}</body></html>"""

def mark(n, x, y):
    return f'<div class="mark" style="left:{x}px;top:{y}px">{n}</div>'

req = screen("req", REQ_TABLE, REQ_INSPECTOR,
    "Ranked 52 requests in 12 features &middot; 9 test now &middot; 14 unclear endpoints sorted by deepseek-chat"
    "<span class='spacer'></span>A high score is a reason to test, not a bug.",
    mark(1, 838, 4) + mark(2, 255, 92) + mark(3, 1345, 104) + mark(4, 1368, 195) + mark(5, 1176, 591) + mark(6, 632, 631))
case = screen("case", CASE_TABLE, CASE_INSPECTOR,
    "8 test cases for Cart from deepseek-chat &middot; untouched ones are replaced if you generate again"
    "<span class='spacer'></span>Saved 14:02 to ~/FirstPick-results/firstpick-assessment.json",
    mark(1, 1384, 190) + mark(2, 1110, 567) + mark(3, 535, 630) + mark(4, 1015, 620))

(OUT / "redesign-requests.html").write_text(req, encoding="utf-8")
(OUT / "redesign-requests-dark.html").write_text(req.replace('<body class="">', '<body class="dark">'), encoding="utf-8")
(OUT / "redesign-test-cases-dark.html").write_text(case.replace('<body class="">', '<body class="dark">'), encoding="utf-8")
(OUT / "redesign-test-cases.html").write_text(case, encoding="utf-8")
print("wrote", OUT / "redesign-requests.html", OUT / "redesign-test-cases.html")
