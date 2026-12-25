import importlib.util
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('rag_eval', Path(__file__).with_name('rag_eval.py'))
rag_eval = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rag_eval)


class EvalTest(unittest.TestCase):
    def test_failed_request_remains_in_denominator(self):
        cases = [{'id': 'a', 'question': 'a', 'expected_files': ['doc'], 'expected_keywords': ['ok']},
                 {'id': 'b', 'question': 'b', 'expected_files': ['doc'], 'expected_keywords': ['ok']}]
        response = {'reply': 'ok [1]', 'sources': [{'index': 1, 'file_name': 'doc'}], 'verification': {'faithfulness': 'HIGH'}}
        with patch.object(rag_eval, 'call_rag', side_effect=[response, OSError('offline')]):
            result = rag_eval.metrics(rag_eval.evaluate('unused', cases, 1))
        self.assertEqual(.5, result['hit_at_k'])
        self.assertEqual(.5, result['keyword_coverage'])
        self.assertEqual(.5, result['failure_rate'])
        self.assertEqual(.5, result['verification_coverage'])

    def test_invalid_citation_and_outage_are_not_refusal(self):
        cases = [{'id': 'a', 'question': 'a', 'expected_files': ['doc']}, {'id': 'b', 'question': 'b', 'expected_refusal': True}]
        with patch.object(rag_eval, 'call_rag', side_effect=[{'reply': '[9]', 'sources': [{'index': 1, 'file_name': 'doc'}]},
                                                          {'reply': '不可用', 'retrieval': {'status': 'UNAVAILABLE'}}]):
            rows = rag_eval.evaluate('unused', cases, 1)
        self.assertFalse(rows[0]['citation_valid'])
        self.assertFalse(rows[1]['refusal_pass'])
        self.assertEqual(1.0, rag_eval.metrics(rows)['mrr'])

    def test_corpus_has_more_than_thirty_cases_and_unique_ids(self):
        cases = rag_eval.load_cases(str(Path(__file__).with_name('eval_set.jsonl')))
        self.assertGreaterEqual(len(cases), 30)
        self.assertGreaterEqual(sum(bool(c.get('history')) for c in cases), 5)
        self.assertGreaterEqual(sum(bool(c.get('expected_refusal')) for c in cases), 4)

    def test_duplicate_ids_fail_validation(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'cases.jsonl'
            path.write_text('{"id":"a","question":"a"}\n' * 2)
            with self.assertRaises(ValueError):
                rag_eval.load_cases(str(path))


if __name__ == '__main__':
    unittest.main()
