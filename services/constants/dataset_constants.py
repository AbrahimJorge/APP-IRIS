import os

_base_dir = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
_flet_assets = os.environ.get("FLET_ASSETS_DIR", "")
_candidate_paths = [
    os.path.join(_base_dir, "assets", "colors.csv"),
    os.path.join(_flet_assets, "colors.csv") if _flet_assets else "",
    os.path.join(_flet_assets, "assets", "colors.csv") if _flet_assets else "",
    os.path.join(os.getcwd(), "assets", "colors.csv"),
    os.path.join("assets", "colors.csv"),
]

CSV_PATH = next((p for p in _candidate_paths if p and os.path.exists(p)), _candidate_paths[0])
GITHUB_URL = "https://raw.githubusercontent.com/codebrainz/color-names/master/output/colors.csv"
