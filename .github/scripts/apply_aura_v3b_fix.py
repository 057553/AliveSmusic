import sys
from pathlib import Path
REPO = Path(".").resolve()
p = "app/src/main/java/btm/m/auraplayer/ui/SettingsPages.kt"
t = (REPO / p).read_text(encoding="utf-8")
broken = '''                            cloudDisabled = false,
                        )
                    }
                if (source == "all") {
                    model.updateSettings {
                        it.copy(
                            cloudSource = "all",
                            kugouOnly = false,
                            cloudDisabled = false,
                            cloudDisplaySources = emptySet(),
                        )
                    }
                } else {'''
fixed = '''                            cloudDisabled = false,
                            cloudDisplaySources = emptySet(),
                        )
                    }
                } else {'''
if fixed in t and broken not in t:
    print("SKIP dedup: already fixed")
elif broken in t:
    t = t.replace(broken, fixed, 1)
    (REPO / p).write_text(t, encoding="utf-8")
    print("OK dedup")
else:
    print("MISS dedup")
    sys.exit(0)
print("V3B_DONE")
