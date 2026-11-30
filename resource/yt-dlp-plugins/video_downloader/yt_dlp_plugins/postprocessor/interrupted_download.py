"""Separate partial downloads by selected format without renaming final media."""

import hashlib
import json
from pathlib import Path

from yt_dlp.postprocessor.common import PostProcessor


class InterruptedDownloadPP(PostProcessor):
    def run(self, info):
        formats = info.get("requested_formats") or [info]
        identity = [(fmt.get("format_id"), fmt.get("protocol")) for fmt in formats]
        key = hashlib.sha256(json.dumps(identity).encode("utf-8")).hexdigest()[:20]
        templates = self.get_param("outtmpl")
        templates["temp"] = str(Path(f"fmt-{key}") / templates["default"])
        return [], info
