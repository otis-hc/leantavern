#!/usr/bin/env python3
"""Screenshots of SillyTavern's own UI at phone size, for side-by-side checks.

ST's client needs a webpack bundle (/lib.js) built with Node, so the page is captured as static
HTML + CSS: scripts are stripped and each screen opens its drawer by class, the way ST's JS would.

    capture.py <SillyTavern dir> <out dir> [screen ...]
"""
import http.server
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import threading

WIDTH, HEIGHT = 412, 915

ST_DIR = pathlib.Path(sys.argv[1]).resolve()
OUT = pathlib.Path(sys.argv[2]).resolve()
PUBLIC = ST_DIR / "public"
FIXTURES = pathlib.Path(__file__).with_name("fixtures.html").read_text()

# Common: no JS, so show what ST shows once loaded (Text Completion / KoboldCpp, connected chat).
BASE_CSS = """
* { transition: none !important; animation: none !important; }
#preloader, #loader, .template_element, #bg_custom, #shadow_popup, #character_popup,
#shadow_select_chat_popup, #movingDivs > div, #dialogue_del_mes, #file_form { display: none !important; }
#bg1 { background-image: url('/backgrounds/__default.jpg'); }
#kobold_horde, #kobold_api, #novel_api, #openai_api, #range_block_openai, #range_block_novel,
#kobold_api-settings, #novel_api-settings, #openai_settings, #kobold_api-presets, #novel_api-presets,
#openai_api-presets, #ai_module_block_novel, #streaming_kobold_block, #streaming_novel_block,
#max_context_unlocked_block, #prompt_cost_block, #labModeWarning, #advanced-formatting-cc-notice,
#sampler_order_block_lcpp, #sampler_priority_block_ooba, #sampler_priority_block_aphrodite,
#beamSearchBlock, #contrastiveSearchBlock, #json_schema_block, #logit_bias_block_ooba,
#cfg_block_ooba, #grammar_block_ooba, #adaptive_p_block,
.displayNone, [data-tg-type]:not([data-tg-type~="koboldcpp"]) { display: none !important; }
#send_but, #mes_impersonate { display: flex !important; }
#textgenerationwebui_api { display: block !important; }
.drawer-content.openDrawer:not(.fillLeft):not(.fillRight) { height: calc(100dvh - 45px) !important; }
"""

SCREENS = {
    "chat": ("", ""),
    "ai-config": ("left-nav-panel", ""),
    "api": ("rm_api_block", ""),
    "formatting": ("AdvancedFormatting", ""),
    "world-info": ("WorldInfo", ""),
    "user-settings": ("user-settings-block", ""),
    "backgrounds": ("Backgrounds", ""),
    "extensions": ("rm_extensions_block", ""),
    "persona": ("PersonaManagement", ""),
    "characters": ("right-nav-panel", "#rm_ch_create_block { display: none !important; }"),
    "character-edit": ("right-nav-panel", "#rm_characters_block { display: none !important; } #rm_ch_create_block { display: flex !important; }"),
    "options": ("", "#options { display: block !important; position: absolute; bottom: 52px; left: 2px; }"),
}


def page(drawer, extra_css):
    html = (PUBLIC / "index.html").read_text()
    html = re.sub(r"<script\b.*?</script>", "", html, flags=re.S)
    if drawer:
        html = re.sub(rf'(id="{drawer}"[^>]*class="[^"]*)closedDrawer', r"\1openDrawer", html)
    html = html.replace("</head>", f"<style>{BASE_CSS}{extra_css}</style></head>")
    html = html.replace('<div id="chat">', '<div id="chat">' + FIXTURES.split("<!--characters-->")[0])
    html = html.replace('<div id="rm_print_characters_block"', FIXTURES.split("<!--characters-->")[1]
                        + '<div id="rm_print_characters_block"')
    return html


class Handler(http.server.SimpleHTTPRequestHandler):
    pages = {}

    def __init__(self, *a, **kw):
        super().__init__(*a, directory=str(PUBLIC), **kw)

    def translate_path(self, path):
        if path.startswith("/backgrounds/__default.jpg"):
            return str(ST_DIR / "default/content/backgrounds/bedroom clean.jpg")
        if path.startswith("/characters/"):
            return str(ST_DIR / "default/content/default_Seraphina.png")
        return super().translate_path(path)

    def do_GET(self):
        name = self.path.strip("/").removesuffix(".html")
        if name in self.pages:
            body = self.pages[name].encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.end_headers()
            self.wfile.write(body)
        else:
            super().do_GET()

    def log_message(self, *_):
        pass


def main():
    wanted = sys.argv[3:] or list(SCREENS)
    Handler.pages = {n: page(*SCREENS[n]) for n in wanted}
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    port = server.server_address[1]
    OUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as profile:
        pathlib.Path(profile, "user.js").write_text(
            'user_pref("browser.shell.checkDefaultBrowser", false);\n')
        for name in wanted:
            subprocess.run(["firefox", "--headless", "--profile", profile, "--no-remote",
                            f"--window-size={WIDTH},{HEIGHT}", "--screenshot", str(OUT / f"{name}.png"),
                            f"http://127.0.0.1:{port}/{name}.html"],
                           check=True, timeout=120, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            print("captured", name)
    server.shutdown()


if __name__ == "__main__":
    if not shutil.which("firefox"):
        sys.exit("firefox not found")
    main()
