"""隔离测试：只允许模拟 Docker 读标签、查账和验权，任何写入或非预期调用均失败。"""
import hashlib
import os
from datetime import date
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
RUNNER = ROOT / 'scripts/deploy/run-init-manifest.sh'
HELPER = ROOT / 'scripts/deploy/r01-host-agent-db.sh'
CONTAINER = 'bk-rag-dev-r01-mysql-1'
VERSION = 'r01-host-agent-runtime-20261221-v1'
BINDING = '172.24.0.1:bk-rag-dev-r01_mysql-data:[{"HostIp":"127.0.0.1","HostPort":"3306"}]'


class R01HostAgentRunnerTest(unittest.TestCase):
    def setUp(self):
        work = ROOT / '.work' / date.today().isoformat() / 'agent-db-runner-tests'
        work.mkdir(parents=True, exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(dir=work)
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        for directory in ('sql', 'bin', 'docker/mysql/checks', 'scripts/deploy'):
            (self.root / directory).mkdir(parents=True)
        shutil.copyfile(HELPER, self.root / 'scripts/deploy' / HELPER.name)
        files = {'sql/ordinary.sql': 'SELECT 1;\n', 'sql/account.sql': 'SELECT 2;\n',
                 'docker/mysql/checks/r01.sql': '-- VERIFY_ACCOUNT\nSELECT 1;\n'}
        for path, data in files.items():
            (self.root / path).write_bytes(data.encode())
        def digest(file):
            return hashlib.sha256(files[file].encode()).hexdigest()
        rows = []
        for number, (phase, version, db, sql) in enumerate([
            ('fresh', 'seed-v1', 'bk_auth', 'sql/ordinary.sql'),
            ('upgrade', 'prior-agent-v1', 'bk_agent', 'sql/ordinary.sql'),
            ('upgrade', 'other-domain-v1', 'bk_rag', 'sql/ordinary.sql'),
            ('r01-host-agent', VERSION, 'bk_agent', 'sql/account.sql'),
            ('upgrade', 'rag-listing-binding-20261224-v1', 'bk_rag', 'sql/ordinary.sql'),
            ('r01-t05', 'r01-t05-listing-20261228-v1', 'bk_listing', 'sql/ordinary.sql'),
            ('r01-t05-reader', 'r01-t05-reader-20261229-v1', 'bk_listing', 'sql/ordinary.sql'),
            ('r01-t05-services', 'r01-t05-services-20261229-v1', 'bk_memory', 'sql/ordinary.sql'),
            ('r01-t05-permission', 'r01-t05-lock-20261229-v1', 'bk_memory', 'sql/ordinary.sql'),
            ('r01-t05-permission', 'r01-t05-sample-20261229-v2', 'bk_memory', 'sql/ordinary.sql'),
            ('r01-t05-addresses', 'r01-t05-addresses-20261230-v1', 'bk_memory', 'sql/ordinary.sql'),
            ('r01-t05-qwen', 'r01-t05-qwen-20261230-v1', 'bk_rag', 'sql/ordinary.sql'),
            ('r01-t05-permission', 'r01-t05-region-20261230-v1', 'bk_memory', 'sql/ordinary.sql'),
        ], 1):
            check = 'docker/mysql/checks/r01.sql'
            rows.append('\t'.join((f'{number:03d}', phase, version, db, sql, digest(sql), check, digest(check))))
        (self.root / 'docker/mysql/init-manifest.tsv').write_text('\n'.join(rows) + '\n', encoding='ascii')
        docker = self.root / 'bin/docker'
        docker.write_bytes(b'''#!/usr/bin/env bash
if [ "$1" = inspect ]; then
  case "$3" in *Config.Labels*) printf '%s\\n' "$OWNER";; *) printf '%s\\n' "$BINDING";; esac
  exit
fi
sql=$(cat)
case "$sql" in
  *"WHERE migration_id<>"*) printf '%s\\n' "$HISTORY" ;;
  *"WHERE migration_id="*) printf '%s\\n' "$PREVIOUS" ;;
  *"COUNT(*) FROM mysql.user"*) printf '%s\\n' "$ACCOUNT" ;;
  *VERIFY_ACCOUNT*) printf '0\\n' ;;
  *) printf 'unexpected docker call\\n' >&2; exit 99 ;;
esac
''')
        docker.chmod(0o755)
        self.bash = shutil.which('bash')
        if os.name == 'nt' and (git_bash := Path(os.environ['ProgramFiles']) / 'Git/bin/bash.exe').is_file():
            self.bash = str(git_bash)
        if not self.bash:
            self.skipTest('bash unavailable')
        self.history = f"prior-agent-v1:{digest('sql/ordinary.sql')}:{digest(check)}"
        self.previous = f"{digest('sql/account.sql')}:{digest(check)}"

    def call(self, mode='r01-host-agent', dry=False, **overrides):
        env = dict(os.environ, BK_INIT_ROOT=str(self.root), PATH=str(self.root / 'bin') + os.pathsep + os.environ['PATH'],
                   OWNER='bk-rag-dev-r01:mysql', BINDING=BINDING, HISTORY=self.history, PREVIOUS='', ACCOUNT='1')
        env.update(overrides)
        args = [self.bash, str(RUNNER), '--mode', mode, '--container', CONTAINER]
        return subprocess.run(args + (['--dry-run'] if dry else []), env=env, capture_output=True, text=True)

    def test_services_and_permission_are_opt_in(self):
        services = self.call('r01-t05-services', dry=True)
        self.assertEqual(['008 r01-t05-services-20261229-v1 -> bk_memory [r01-t05-services]'], services.stdout.splitlines())
        permission = self.call('r01-t05-permission', dry=True)
        self.assertEqual(['009 r01-t05-lock-20261229-v1 -> bk_memory [r01-t05-permission]',
                          '010 r01-t05-sample-20261229-v2 -> bk_memory [r01-t05-permission]',
                          '013 r01-t05-region-20261230-v1 -> bk_memory [r01-t05-permission]'], permission.stdout.splitlines())
        self.assertEqual(['011 r01-t05-addresses-20261230-v1 -> bk_memory [r01-t05-addresses]'],
                         self.call('r01-t05-addresses', dry=True).stdout.splitlines())
        self.assertEqual(['012 r01-t05-qwen-20261230-v1 -> bk_rag [r01-t05-qwen]'],
                         self.call('r01-t05-qwen', dry=True).stdout.splitlines())
        for mode in ('fresh', 'upgrade', 'r01-host-agent', 'r01-t05', 'r01-t05-reader'):
            text = self.call(mode, dry=True).stdout
            self.assertNotIn('r01-t05-services', text)
            self.assertNotIn('r01-t05-permission', text)
            self.assertNotIn('r01-t05-addresses', text)
            self.assertNotIn('r01-t05-qwen', text)

    def test_only_opt_in_and_no_legacy_mode_weakening(self):
        self.assertEqual('004 ' + VERSION + ' -> bk_agent [r01-host-agent]', self.call(dry=True).stdout.strip())
        for mode in ('fresh', 'upgrade'):
            r = self.call(mode, dry=True)
            self.assertEqual(0, r.returncode, r.stderr)
            self.assertNotIn(VERSION, r.stdout)
            self.assertEqual(64, self.call(mode).returncode)
        self.assertEqual(64, self.call(OWNER='bk-anent-dev:mysql').returncode)
        self.assertEqual(64, self.call(BINDING='another-volume').returncode)

    def test_t05_reuses_only_the_existing_r01_and_requires_both_pinned_inputs(self):
        scoped = self.call('r01-t05', dry=True)
        self.assertEqual(0, scoped.returncode, scoped.stderr)
        self.assertEqual(['005 rag-listing-binding-20261224-v1 -> bk_rag [upgrade]',
                          '006 r01-t05-listing-20261228-v1 -> bk_listing [r01-t05]'], scoped.stdout.splitlines())
        for mode in ('fresh', 'upgrade', 'r01-host-agent'):
            self.assertNotIn('r01-t05-listing-', self.call(mode, dry=True).stdout)
        bad = self.root / 'listing'
        bad.mkdir()
        (bad / 'source.json').write_bytes(b'[]')
        self.assertEqual(65, self.call('r01-t05', R01_T05_INPUT=str(self.root)).returncode)

    def test_probe_tracks_project_driver_and_agent_jdbc_defaults(self):
        import re
        template = (ROOT / 'nacos/agent-service.yaml').read_text('utf-8')
        jdbc = next(line.split('url: ', 1)[1] for line in template.splitlines() if 'url: jdbc:mysql:' in line)
        jdbc = jdbc.replace('${MYSQL_HOST:mysql}', '127.0.0.1')
        jdbc = re.sub(r'\$\{\w+:([^}]+)\}', r'\1', jdbc)
        self.assertIn('URL = "' + jdbc + '"', (HELPER.parent / 'R01HostAgentJdbc.java').read_text('utf-8'))
        version = re.search(r'<mysql.version>([^<]+)</mysql.version>', (ROOT / 'pom.xml').read_text('utf-8'))[1]
        self.assertIn(f'/{version}/mysql-connector-j-{version}.jar', HELPER.read_text('utf-8'))

    def test_unselected_file_corruption_still_aborts(self):
        (self.root / 'sql/ordinary.sql').write_bytes(b'changed')
        r = self.call(dry=True)
        self.assertEqual(65, r.returncode)
        self.assertIn('Checksum mismatch: seed-v1', r.stderr)

    def test_no_repair_on_changed_history_or_account(self):
        for settings, message in ((dict(HISTORY='different'), 'bk_agent ledger'),
                                  (dict(PREVIOUS='different'), 'checksum changed'),
                                  (dict(ACCOUNT='1'), 'Existing Agent account differs'),
                                  (dict(ACCOUNT='0', PREVIOUS=self.previous), 'Existing Agent account differs')):
            with self.subTest(message=message, settings=settings):
                r = self.call(**settings)
                self.assertEqual(65, r.returncode, r.stderr)
                self.assertIn(message, r.stderr)

    def test_reader_only_runs_in_its_own_mode(self):
        result = self.call('r01-t05-reader', dry=True)
        self.assertEqual(0, result.returncode)
        self.assertEqual('007 r01-t05-reader-20261229-v1 -> bk_listing [r01-t05-reader]', result.stdout.strip())
        for mode in ('fresh', 'upgrade', 'r01-host-agent', 'r01-t05'):
            self.assertNotIn('r01-t05-reader', self.call(mode, dry=True).stdout)

    def test_reader_rejects_address_changes_existing_accounts_and_grant_drift(self):
        # 模拟工作台与 SQL。禁止真的登录、建号或调整授权。
        script = r"""
set -eu
source scripts/deploy/r01-t05-reader.sh
ROOT=$PWD
check=docker/mysql/checks/r01-t05-reader.sql
version=test-reader
previous="$1"
t05_reader_source() { printf '%s' "$ADDR"; }
mysql_sql() {
  local sql
  sql=$(cat)
  case "$sql" in
    *"COUNT(*) FROM mysql.user WHERE User='r01_t05_listing_ro'"*) printf '1' ;;
    *"account_locked='N'"*) printf '%s' "$VALID" ;;
    *) exit 99 ;;
  esac
}
apply_t05_reader
"""
        for address, previous, valid, code in (
                ('172.24.0.15', 'recorded', '1', 0),
                ('172.24.0.15', 'recorded', '0', 65),
                ('172.24.0.15', '', '1', 65),
                ('172.24.0.1', 'recorded', '1', 65),
                ('172.24.0.255', 'recorded', '1', 65),
                ('%', 'recorded', '1', 65)):
            with self.subTest(address=address, previous=previous, valid=valid):
                result = subprocess.run([self.bash, '-c', script, 'reader', previous], cwd=ROOT,
                                        env=dict(os.environ, ADDR=address, VALID=valid), capture_output=True)
                self.assertEqual(code, result.returncode, result.stderr)
                if not code:
                    self.assertIn(b'apply=0', result.stdout)


if __name__ == '__main__':
    unittest.main()
