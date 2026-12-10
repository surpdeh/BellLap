#!/usr/bin/env python3
"""The private fixture bucket through the Cloudflare REST API, for machines with an API token but no S3 key pair
(the cloud container: its proxy adds the token, so CLOUDFLARE_API_TOKEN may be unset there).

Usage: r2api.py sync PREFIX DEST     every object under PREFIX into DEST (the PREFIX part of the key dropped);
                                     an object whose local file already has the same size is skipped
       r2api.py get KEY DEST         one object into the file DEST
       r2api.py put SRC KEY          one file up; refuses to overwrite an existing object

Env: FIXTURES_CF_ACCOUNT (account id), FIXTURES_S3_BUCKET (default belllap-fixtures), CLOUDFLARE_API_TOKEN (optional).
"""
import concurrent.futures
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

API = "https://api.cloudflare.com/client/v4/accounts/%s/r2/buckets/%s"


def base():
    return API % (os.environ["FIXTURES_CF_ACCOUNT"], os.environ.get("FIXTURES_S3_BUCKET", "belllap-fixtures"))


def request(url, data=None, method="GET"):
    """One API call; a 429 (the API's rate limit) is retried with backoff, any other error raises."""
    req = urllib.request.Request(url, data=data, method=method)
    token = os.environ.get("CLOUDFLARE_API_TOKEN")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for wait in (2, 4, 8, 16, 32, 0):
        try:
            return urllib.request.urlopen(req)
        except urllib.error.HTTPError as e:
            if e.code != 429 or not wait:
                raise
            time.sleep(wait)


def obj_url(key):
    return base() + "/objects/" + urllib.parse.quote(key, safe="")


def listing(prefix):
    cursor = None
    while True:
        q = {"prefix": prefix, "per_page": 1000}
        if cursor:
            q["cursor"] = cursor
        page = json.load(request(base() + "/objects?" + urllib.parse.urlencode(q)))
        if not page.get("success"):
            raise SystemExit("listing failed: %s" % page.get("errors"))
        yield from page["result"]
        cursor = (page.get("result_info") or {}).get("cursor")
        if not (page.get("result_info") or {}).get("is_truncated") or not cursor:
            return


def get(key, dest):
    os.makedirs(os.path.dirname(dest) or ".", exist_ok=True)
    with request(obj_url(key)) as r, open(dest + ".part", "wb") as f:
        while chunk := r.read(1 << 20):
            f.write(chunk)
    os.replace(dest + ".part", dest)


def sync(prefix, dest):
    """Each request takes seconds through the API, so objects come down 16 at a time."""
    todo, skipped = [], 0
    for o in listing(prefix):
        local = os.path.join(dest, o["key"][len(prefix):])
        if os.path.exists(local) and os.path.getsize(local) == o["size"]:
            skipped += 1
        else:
            todo.append((o["key"], local))
    with concurrent.futures.ThreadPoolExecutor(16) as pool:
        list(pool.map(lambda t: get(*t), todo))
    print("fetched %d, kept %d unchanged, under %s" % (len(todo), skipped, prefix))


def put(src, key):
    if any(o["key"] == key for o in listing(key)):
        raise SystemExit("refusing to overwrite %s" % key)
    with open(src, "rb") as f:
        request(obj_url(key), data=f.read(), method="PUT").close()


def main():
    cmd, *args = sys.argv[1:] or ["-h"]
    {"sync": sync, "get": get, "put": put}.get(cmd, lambda *_: sys.exit(__doc__))(*args)


if __name__ == "__main__":
    main()
