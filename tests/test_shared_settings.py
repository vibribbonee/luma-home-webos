"""The TV app, its runtime script, LumaX and Home Assistant must agree on which settings are shared."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent


def js_keys():
    text = (ROOT / 'src/com.spinoff.lumahome/app.js').read_text()
    body = re.search(r"var SHARED=\{([^}]*)\}", text).group(1)
    return set(re.findall(r"([a-z0-9_]+):'[sbnj]'", body))


def python_keys():
    text = (ROOT / 'tools/runtime-config.py').read_text()
    body = re.search(r"^SHARED=\{(.*)\}$", text, re.M).group(1)
    return set(re.findall(r"'([a-z0-9_]+)':", body))


def java_keys():
    text = (ROOT / 'android-native/app/src/main/java/com/gathin/tvhome/SharedSettings.java').read_text()
    body = re.search(r"KEYS = Collections\.unmodifiableSet\(new HashSet<>\(Arrays\.asList\((.*?)\)\)\);", text, re.S).group(1)
    return set(re.findall(r'"([a-z0-9_]+)"', body))


class SharedSettingsTest(unittest.TestCase):
    def test_same_keys_everywhere(self):
        tv, script, lumax = js_keys(), python_keys(), java_keys()
        self.assertTrue(tv)
        self.assertEqual(tv, script)
        self.assertEqual(tv, lumax)

    def test_home_assistant_knows_every_shared_key(self):
        const = (ROOT / 'custom_components/luma_home/const.py').read_text()
        for key in js_keys():
            self.assertRegex(const, r"['\"]%s['\"]" % key, key)

    def test_runtime_config_merges_newest(self):
        import importlib.util, json, os, sys, tempfile
        path = ROOT / 'tools/runtime-config.py'
        sys.path.insert(0, str(path.parent))
        spec = importlib.util.spec_from_file_location('runtime_config', path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with tempfile.TemporaryDirectory() as root:
            module.ROOT = root
            changed = module.merge_shared({'values': {'theme': 'Forest', 'idle': 5, 'bogus': 1, 'columns': 9},
                                           'times': {'theme': 10, 'idle': 10, 'bogus': 10, 'columns': 10}})
            self.assertEqual(changed, {'theme': 'Forest', 'idle': 5})
            self.assertEqual(module.merge_shared({'values': {'theme': 'Coast'}, 'times': {'theme': 5}}), {})
            self.assertEqual(module.merge_shared({'values': {'theme': 'Coast'}, 'times': {'theme': 20}}), {'theme': 'Coast'})
            with open(os.path.join(root, 'shared.json')) as f:
                saved = json.load(f)
            self.assertEqual(saved['values']['theme'], 'Coast')
            self.assertEqual(saved['times']['idle'], 10)


if __name__ == '__main__':
    unittest.main()
