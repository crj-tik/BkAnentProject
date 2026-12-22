"""宿主选择器的离线回归：模拟 Docker/中央核验，不启动 JVM、不触碰运行栈。"""
from contextlib import ExitStack, redirect_stdout
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location('runner', Path(__file__).with_name('r01-host-rag.py'))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)
LOOP = {'HostIp': '127.0.0.1', 'HostPort': '9200'}
IP = '10.0.1.2'
LIVE = {'HostIp': IP, 'HostPort': '9200'}


def facts(rows):
    return subprocess.CompletedProcess([], 0, json.dumps({'9200/tcp': rows}).encode())


class GuardedTest(unittest.TestCase):
    def test_only_exact_proof_authorizes_and_no_publisher_or_endpoint_from_env(self):
        for rc in (0, 1, 2):
            with self.subTest(rc=rc), patch.dict(runner.os.environ, {'RAG_ELASTICSEARCH_URIS': 'bad',
                    'JAVA_TOOL_OPTIONS': 'bad', 'OS': 'Windows_NT'}), patch.object(subprocess, 'run', side_effect=[
                    facts([LIVE, LOOP]), subprocess.CompletedProcess([], rc, b'PASS')]) as run:
                if rc:
                    with self.assertRaises(runner.Blocked): runner.checked_address(runner.base_environment())
                else:
                    self.assertEqual(IP, runner.checked_address(runner.base_environment()))
                command = run.call_args.args[0]
                self.assertEqual(command, [sys.executable, '-I', str(runner.ROOT/'scripts/local/r01-es-localhost-publish.py'),
                                           'check', '--address', IP])
                env = run.call_args.kwargs['env']
                self.assertEqual('Windows_NT', env['OS'])
                self.assertFalse({'RAG_ELASTICSEARCH_URIS', 'JAVA_TOOL_OPTIONS'} & env.keys())

    def test_ambiguous_unbound_wrong_port_or_non_private_never_reaches_guard(self):
        for rows in ([LOOP], [LIVE], [LOOP, LOOP], [LOOP, LIVE, LIVE],
                     [LOOP, dict(LIVE, HostPort='9201')],
                     *([LOOP, dict(LIVE, HostIp=addr)] for addr in ('::1', '0.0.0.0', '127.0.0.2', '8.8.8.8', '10.01.0.2'))):
            with self.subTest(rows=rows), patch.object(subprocess, 'run', return_value=facts(rows)) as run:
                with self.assertRaises((ValueError, runner.Blocked)): runner.checked_address({})
                run.assert_called_once()

    def test_live_modes_refuse_before_jvm_setup_and_never_fall_back(self):
        for entry in (lambda: runner.launch(True, True), runner.guarded_probe):
            with self.subTest(entry=entry), patch.object(runner, 'checked_address', side_effect=runner.Blocked('denied')) as guard, \
                    patch.object(runner, 'java17') as java, patch.object(runner, 'check_artifact') as artifact:
                with self.assertRaisesRegex(runner.Blocked, 'denied'): entry()
                guard.assert_called_once()
                java.assert_not_called()
                artifact.assert_not_called()

    def test_changed_address_after_compilation_aborts_before_probe(self):
        with patch.object(runner, 'checked_address', side_effect=[IP, '10.0.1.3']), patch.object(runner, 'java17'), \
                patch.object(runner, 'compile_adapter'), patch.object(subprocess, 'run') as run:
            with self.assertRaisesRegex(runner.Blocked, 'changed'): runner.guarded_probe()
            run.assert_not_called()

    def test_host_requires_in_process_result_and_preserves_debug_isolation(self):
        for marker in (True, False):
            with self.subTest(marker=marker), ExitStack() as stack:
                def stub(name, **kwargs): return stack.enter_context(patch.object(runner, name, **kwargs))
                stub('check_artifact')
                stub('environment', return_value=({}, {'RAG_ELASTICSEARCH_URIS': 'http://127.0.0.1:9200'}))
                stub('java17', return_value=Path('java.exe'))
                stub('registry_members', return_value={'providers:auth': [('127.0.0.1', 1000)]})
                stub('is_listening', return_value=False)
                stub('checked_address', return_value=IP)
                stub('compile_adapter', return_value=['adapter'])
                popen = stack.enter_context(patch.object(subprocess, 'Popen'))
                proc = popen.return_value
                proc.poll.side_effect = [None, None, None] if marker else [None, 1, 1, 1]

                def liveness(*_):
                    if marker: (Path(popen.call_args.kwargs['cwd'])/'guarded-es-read-ok').touch()
                    return {'status': 'UP'}

                stub('get_json', side_effect=liveness)
                stack.enter_context(patch.object(runner.time, 'sleep'))
                stack.enter_context(redirect_stdout(io.StringIO()))
                if marker:
                    runner.launch(True, True)
                    proc.terminate.assert_called_once()
                else:
                    with self.assertRaisesRegex(runner.Blocked, 'in-process'): runner.launch(True, True)
                args = popen.call_args.args[0]
                env = popen.call_args.kwargs['env']
                self.assertEqual(env['RAG_ELASTICSEARCH_URIS'], 'http://' + IP + ':9200')
                self.assertIn('--spring.elasticsearch.uris=' + env['RAG_ELASTICSEARCH_URIS'], args)
                self.assertIn(['adapter', 'host', IP], [args[i:i+3] for i in range(len(args))])
                self.assertIn('--server.address=127.0.0.1', args)
                self.assertIn('-Ddubbo.provider.export=false', args)
                self.assertEqual('false', env['RAG_INDEX_WORKER_ENABLED'])
                self.assertEqual('host-debug-no-provider-credential', env['SILICONFLOW_API_KEY'])
                self.assertFalse(Path(env['RAG_MODEL_BUDGET_FILE']).exists())

    def test_default_debugger_does_not_inspect_publication(self):
        with patch.object(runner, 'check_artifact', side_effect=runner.Blocked('normal path')), \
                patch.object(runner, 'checked_address') as guard:
            with self.assertRaisesRegex(runner.Blocked, 'normal path'): runner.launch(True)
            guard.assert_not_called()


if __name__ == '__main__':
    unittest.main()
