"""Keep local Team Sync deployment settings out of integration test processes."""
import os


def lab_env():
    return {
        key: value for key, value in os.environ.items()
        if not key.upper().startswith(("SYNC_", "SERVER_"))
    }
