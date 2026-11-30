"""Exercise a confirmed evaluation snapshot against successive local CI services."""

import argparse
import base64
import hashlib
import json
import os
import uuid
from pathlib import Path
from urllib.request import Request, urlopen

BASE_URL = "http://127.0.0.1:18080"
BOARD = "/api/internal/evaluation/boards/19931006"
FIXTURE = Path(__file__).resolve().parents[2] / "official-start/src/test/resources/contracts/r6/evaluation-snapshots.json"


def api(path, headers=None, body=None):
    request = Request(
        BASE_URL + path,
        headers={"Content-Type": "application/json", **(headers or {})},
        data=json.dumps(body).encode() if body is not None else None,
    )
    with urlopen(request, timeout=10) as response:
        return json.load(response)["data"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("write", "read"))
    parser.add_argument("checkpoint", type=Path)
    args = parser.parse_args()
    login = api("/api/auth/login", body={
        "auth_type": "username-password", "auth_id": "ci-snapshot-a",
        "verify": os.environ["SNAPSHOT_FIXTURE_PASSWORD"],
    })
    headers = {
        "X-Service-Token": os.environ["EVALUATION_SNAPSHOT_SERVICE_TOKEN"],
        "X-Evaluation-User-Token": login["token"],
    }
    if args.mode == "write":
        initial = api(BOARD + "/snapshot", headers)
        assert initial["storedRevision"] == 0 and initial["baseRevision"] == 7
        commit = json.loads(FIXTURE.read_text())["one"]
        operation = str(uuid.uuid4())
        commit.update(operationId=operation, expectedStoredRevision=0)
        receipt = api(BOARD + "/commits", headers, commit)
        assert receipt["revision"] == 8
        assert receipt["digest"] == hashlib.sha256(base64.b64decode(commit["state"])).hexdigest()
        saved = api(BOARD + "/snapshot", headers)
        assert saved["storedRevision"] == receipt["revision"]
        assert saved["state"] == commit["state"] and saved["authors"] == commit["authors"]
        args.checkpoint.write_text(json.dumps({"operation": operation, "receipt": receipt, "saved": saved}))
        print("Candidate confirmed revision 8, authors and matching SHA-256 digest.")
    else:
        expected = json.loads(args.checkpoint.read_text())
        assert api(BOARD + "/snapshot", headers) == expected["saved"]
        assert api(BOARD + "/commits/" + expected["operation"], headers) == expected["receipt"]
        print("Previous release read the same snapshot, authors, revision and original receipt.")


if __name__ == "__main__":
    main()
