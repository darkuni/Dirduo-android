"""Prints why each unit test failed, short enough for a CI annotation."""
import glob
import xml.etree.ElementTree as ET
for f in glob.glob("app/build/test-results/testDebugUnitTest/*.xml"):
    for c in ET.parse(f).getroot().iter("testcase"):
        for x in c.findall("failure"):
            lines = (x.text or "").splitlines()
            print(c.get("name"), "|", (x.get("message") or "")[:200].replace("\n", " "), "|", " < ".join(l.strip()[3:] for l in lines if "dirduo" in l)[:300], "|", " ".join(l for l in lines if l.startswith("Caused"))[:200])
