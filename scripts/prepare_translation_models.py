"""Download the pinned translation-only NCNN models; verify size and SHA-256."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import urllib.parse
import urllib.request

CHUNK_SIZE = 1024 * 1024
ALLOWED_ROLES = {"layout", "detector", "ocr", "mask", "inpainter"}


def validate_model_name(name: str, destination: Path) -> Path:
    """Validate that model['name'] is a plain leaf filename contained inside destination."""
    if not isinstance(name, str) or not name or name in {".", ".."}:
        raise ValueError(f"Invalid model filename: {name!r}")
    if "/" in name or "\\" in name or "\x00" in name:
        raise ValueError(f"Invalid model filename (path separator or NUL): {name!r}")
    if Path(name).name != name:
        raise ValueError(f"Model filename must be a plain leaf name: {name!r}")
    resolved_dest = destination.resolve()
    candidate = destination / name
    if candidate.is_symlink():
        raise ValueError(f"Refusing symlinked model target: {candidate}")
    resolved_target = candidate.resolve()
    if resolved_target.parent != resolved_dest:
        raise ValueError(f"Model target escapes destination directory: {name!r}")
    return candidate


def validate_https_url(url: str) -> str:
    """Allow only HTTPS URLs with a non-empty network location."""
    if not isinstance(url, str) or not url:
        raise ValueError(f"Invalid model URL: {url!r}")
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme.lower() != "https" or not parsed.netloc:
        raise ValueError(f"Only https:// URLs are allowed for model downloads: {url!r}")
    return url


class HttpsOnlyRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Reject redirects to any non-HTTPS URL (e.g. http://, file://, ftp://)."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        resolved = urllib.parse.urljoin(req.full_url, newurl)
        validate_https_url(resolved)
        return super().redirect_request(req, fp, code, msg, headers, resolved)


def is_valid_model_file(path: Path, expected_size: int, expected_sha256: str) -> bool:
    if path.is_symlink() or not path.is_file():
        return False
    if path.stat().st_size != expected_size:
        return False
    hasher = hashlib.sha256()
    with path.open("rb") as stream:
        while chunk := stream.read(CHUNK_SIZE):
            hasher.update(chunk)
    return hasher.hexdigest().lower() == expected_sha256.lower()


def download_model(
    url: str,
    target: Path,
    expected_size: int,
    expected_sha256: str,
    opener: urllib.request.OpenerDirector | None = None,
) -> None:
    validate_https_url(url)
    if not isinstance(expected_size, int) or expected_size <= 0:
        raise ValueError(f"Invalid expected size for {target.name}: {expected_size!r}")
    temporary = validate_model_name(target.name + ".part", target.parent)
    http_opener = opener or urllib.request.build_opener(HttpsOnlyRedirectHandler)
    moved = False
    try:
        hasher = hashlib.sha256()
        written = 0
        with http_opener.open(url, timeout=120) as response, temporary.open("wb") as output:
            while chunk := response.read(CHUNK_SIZE):
                written += len(chunk)
                if written > expected_size:
                    raise RuntimeError(
                        f"Download exceeds expected size ({expected_size} bytes): {target.name}"
                    )
                hasher.update(chunk)
                output.write(chunk)
        if written != expected_size or hasher.hexdigest().lower() != expected_sha256.lower():
            raise RuntimeError(f"Checksum/size mismatch: {target.name}")
        temporary.replace(target)
        moved = True
    finally:
        if not moved:
            temporary.unlink(missing_ok=True)


def main() -> None:
    root = Path(__file__).resolve().parents[1]
    manifest = json.loads((root / "yakuyomi-engine/models.json").read_text(encoding="utf-8"))
    destination = root / ".translation-models"
    destination.mkdir(exist_ok=True)
    opener = urllib.request.build_opener(HttpsOnlyRedirectHandler)
    for model in manifest["models"]:
        if model["role"] not in ALLOWED_ROLES:
            continue
        target = validate_model_name(model["name"], destination)
        expected_size = model["size"]
        expected_sha256 = model["sha256"]
        if not is_valid_model_file(target, expected_size, expected_sha256):
            print("Downloading", model["name"], flush=True)
            download_model(
                url=model["url"],
                target=target,
                expected_size=expected_size,
                expected_sha256=expected_sha256,
                opener=opener,
            )
        print("Verified", model["name"], flush=True)
    print(destination)


if __name__ == "__main__":
    main()
