# Retry transient network failures for the emulator test runner's own HTTP requests.
import sys, time, urllib.request, urllib.error

_original = urllib.request.urlopen

def _retry(url, *args, **kwargs):
    target = url.full_url if isinstance(url, urllib.request.Request) else str(url)
    if not target.startswith("https://relay.canberravision.com/"):
        return _original(url, *args, **kwargs)
    for attempt in range(4):
        try:
            return _original(url, *args, **kwargs)
        except urllib.error.HTTPError:
            raise
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as e:
            if attempt == 3:
                raise
            print(f"Retrying relay request after {type(e).__name__}", file=sys.stderr, flush=True)
            time.sleep(2 * (attempt + 1))

urllib.request.urlopen = _retry
