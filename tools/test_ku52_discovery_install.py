"""Discovery installer helpers; no systemctl, Docker, browser or database mutations."""
import importlib.util
from pathlib import Path
import unittest

SOURCE=Path(__file__).resolve().parents[1]/'deploy/ku52-sync'
spec=importlib.util.spec_from_file_location('discovery_install',SOURCE/'install-discovery.py')
installer=importlib.util.module_from_spec(spec);spec.loader.exec_module(installer)

class DiscoveryInstallTests(unittest.TestCase):
    def test_image_keeps_jar_readable_for_non_root_runtime(self):
        self.assertEqual(installer.dockerfile('yuhetang-java-api:baseline'),'FROM yuhetang-java-api:baseline\nCOPY --chmod=0444 reservation.jar /app/reservation.jar\n')
        self.assertRaises(ValueError,installer.dockerfile,'baseline\nRUN something')

    def test_only_browser_path_is_copied_from_worker_environment(self):
        environment=installer.browser_environment('"PLAYWRIGHT_BROWSERS_PATH=/opt/yuhetang-ku52-sync/browsers" "PRIVATE_TOKEN=fixture"')
        self.assertEqual(environment,{'PLAYWRIGHT_BROWSERS_PATH':'/opt/yuhetang-ku52-sync/browsers'})
        unit=installer.service_unit((SOURCE/'yuhetang-ku52-discovery.service').read_text(),environment)
        self.assertIn('Environment="PLAYWRIGHT_BROWSERS_PATH=/opt/yuhetang-ku52-sync/browsers"\n',unit)
        self.assertNotIn('PRIVATE_TOKEN',unit)

    def test_default_browser_location_and_systemd_escaping(self):
        self.assertEqual(installer.service_unit('[Service]\nType=oneshot\n',{}),'[Service]\nType=oneshot\n')
        unit=installer.service_unit('[Service]\nType=oneshot\n',{'PLAYWRIGHT_BROWSERS_PATH':'/opt/browser 100%/cache'})
        self.assertIn('/opt/browser 100%%/cache',unit)
        self.assertRaises(ValueError,installer.browser_environment,'PLAYWRIGHT_BROWSERS_PATH=relative')
        self.assertRaises(ValueError,installer.browser_environment,'"PLAYWRIGHT_BROWSERS_PATH=/opt/browser\ncache"')

if __name__=='__main__':unittest.main()
