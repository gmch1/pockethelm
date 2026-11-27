"""Cleanup tests use synthetic RPCs only; never start a model."""
import unittest
from unittest.mock import Mock, patch
import image_e2e as smoke


class CleanupTests(unittest.TestCase):
    def test_codex_waits_for_terminal_before_archive_and_remove(self):
        calls = []
        replies = iter([[{'id': 't', 'status': 'inProgress'}], [{'id': 't', 'status': 'inProgress'}],
                        [{'id': 't', 'status': 'interrupted'}]])
        def call(method, params):
            calls.append(method)
            if method == 'thread/turns/list': return {'data': next(replies)}
            return {}
        with patch.object(smoke.time, 'sleep'):
            smoke.cleanup_codex(Mock(call=call), 's', '/tmp/test-only')
        self.assertEqual(calls, ['thread/turns/list', 'turn/interrupt', 'thread/turns/list',
            'thread/turns/list', 'thread/archive', 'fs/remove'])

    def test_codex_does_not_remove_file_when_stop_cannot_be_verified(self):
        client = Mock()
        client.call.side_effect = RuntimeError('unreachable')
        with self.assertRaises(RuntimeError): smoke.cleanup_codex(client, 's', '/tmp/test-only')
        self.assertEqual([c.args[0] for c in client.call.call_args_list], ['thread/turns/list'])

    def test_codex_archive_failure_still_removes_terminal_image_and_reports_error(self):
        for rows in ([], [{'id': 't', 'status': 'completed'}]):
            with self.subTest(rows=rows):
                calls = []
                def call(method, params):
                    calls.append(method)
                    if method == 'thread/turns/list': return {'data': rows}
                    if method == 'thread/archive': raise RuntimeError('no rollout found')
                    return {}
                with self.assertRaisesRegex(RuntimeError, 'archive'):
                    smoke.cleanup_codex(Mock(call=call), 's', '/tmp/test-only')
                self.assertEqual(calls[-1], 'fs/remove')

    def test_codex_reports_both_independent_cleanup_failures(self):
        def call(method, params):
            if method == 'thread/turns/list': return {'data': []}
            raise RuntimeError(method)
        with self.assertRaisesRegex(RuntimeError, 'archive.*fs/remove'):
            smoke.cleanup_codex(Mock(call=call), 's', '/tmp/test-only')


if __name__ == '__main__': unittest.main()
