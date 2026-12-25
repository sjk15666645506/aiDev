import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('ingest', Path(__file__).with_name('ingest.py'))
ingest = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ingest)


class IngestTest(unittest.TestCase):
    def args(self):
        return ingest.build_parser().parse_args(['--base-url', 'http://test'])

    def test_html_extraction_keeps_content_and_excludes_script_navigation(self):
        self.assertEqual('A & B', ingest._html_to_text('<nav>Menu</nav><script>bad()</script><p>A &amp; B</p>'))

    def test_same_name_paths_remain_distinct_and_second_sync_skips(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'a').mkdir()
            (root / 'b').mkdir()
            (root / 'a' / 'same.md').write_text('one')
            (root / 'b' / 'same.md').write_text('two')
            with patch.object(ingest, 'sync_one', side_effect=['id-a', 'id-b']) as sync:
                ingest.cmd_sync(root, self.args())
                self.assertEqual(2, sync.call_count)
            _, records = ingest.load_manifest(root, 'http://test')
            self.assertEqual(2, len(records))
            with patch.object(ingest, 'sync_one') as sync:
                ingest.cmd_sync(root, self.args())
                sync.assert_not_called()

    def test_failed_update_keeps_identity_and_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / 'a.md'
            path.write_text('changed')
            manifest, _ = ingest.load_manifest(root, 'http://test')
            original = {str(path.resolve()): {'docId': 'id', 'hash': 'old'}}
            ingest.save_manifest(manifest, original)
            with patch.object(ingest, 'sync_one', side_effect=RuntimeError('offline')):
                with self.assertRaises(RuntimeError):
                    ingest.cmd_sync(root, self.args())
            self.assertEqual(original, ingest.load_manifest(root, 'http://test')[1])

    def test_deletion_is_scoped_to_manifest_not_other_sources(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manifest, _ = ingest.load_manifest(root, 'http://test')
            ingest.save_manifest(manifest, {str(root / 'deleted.md'): {'docId': 'owned', 'hash': 'old'}})
            with patch.object(ingest, 'request', return_value={'deleted': 'owned'}) as request:
                ingest.cmd_sync(root, self.args())
            request.assert_called_once_with('http://test', '/docs/delete', {'docId': 'owned'})

    def test_recreate_does_not_delete_collection(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'a.md').write_text('text')
            args = self.args()
            args.recreate = True
            with patch.object(ingest, 'sync_one', return_value='id') as sync, patch.object(ingest, 'request') as request:
                ingest.cmd_sync(root, args)
            sync.assert_called_once()
            request.assert_not_called()

    def test_requirements_declares_watchdog(self):
        requirements = Path(__file__).with_name('requirements.txt').read_text(encoding='utf-8')
        self.assertRegex(requirements, r'(?m)^watchdog(?:[<>=!~].*)?$')

    def test_watch_reports_missing_watchdog_with_install_hint(self):
        with tempfile.TemporaryDirectory() as directory:
            with patch.dict(sys.modules, {'watchdog': None, 'watchdog.events': None, 'watchdog.observers': None}):
                with self.assertRaises(RuntimeError) as raised:
                    ingest.cmd_watch(Path(directory), self.args())
        self.assertIn('watchdog', str(raised.exception))
        self.assertIn('requirements.txt', str(raised.exception))

    def test_dry_run_has_no_backend_or_manifest_writes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'a.md').write_text('text')
            args = self.args()
            args.dry_run = True
            with patch.object(ingest, 'request') as request:
                ingest.cmd_sync(root, args)
            request.assert_not_called()
            self.assertEqual([root / 'a.md'], list(root.iterdir()))


if __name__ == '__main__':
    unittest.main()
