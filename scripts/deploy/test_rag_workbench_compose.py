"""离线检查开发工作台的有效 Compose 配置，不加载业务凭据、不启动 Docker 服务。"""
import json
import os
from pathlib import Path
import subprocess
import unittest


ROOT = Path(__file__).resolve().parents[2]
WORKBENCH = 'bk-rag-workbench-r01'


class RagWorkbenchComposeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # 清除终端中的 COMPOSE_FILE/PROJECT_NAME 与业务凭据，以独立工作台的命令为准。
        env = {k: v for k, v in os.environ.items() if k.upper() in {
            'PATH', 'PATHEXT', 'SYSTEMROOT', 'WINDIR', 'PROGRAMFILES', 'PROGRAMDATA', 'HOME',
            'USERPROFILE', 'APPDATA', 'LOCALAPPDATA', 'TEMP', 'TMP',
        }}
        cmd = ['docker', 'compose', '--env-file', 'docker/dev-infra/rag-workbench.env', '-p', WORKBENCH,
               '-f', 'docker/dev-infra/rag-workbench.yml', 'config', '--format', 'json']
        cls.model = json.loads(subprocess.check_output(cmd, cwd=ROOT, env=env))
        cls.dev = cls.model['services']['rag-workbench']

    def test_existing_private_network_only(self):
        network = self.model['networks']['bk']
        self.assertEqual(WORKBENCH, self.model['name'])
        self.assertEqual({'volume-init', 'rag-workbench'}, set(self.model['services']))
        self.assertTrue(network['external'])
        self.assertEqual('bk-rag-dev-r01_bk', network['name'])
        self.assertEqual({'bk'}, set(self.dev['networks']))
        self.assertFalse(self.dev.get('ports'))
        self.assertEqual('none', self.model['services']['volume-init']['network_mode'])

    def test_no_runtime_credentials_or_host_control(self):
        self.assertEqual('1000:1000', self.dev['user'])
        self.assertTrue(self.dev['read_only'])
        self.assertFalse(self.dev.get('privileged'))
        self.assertEqual(['ALL'], self.dev['cap_drop'])
        self.assertFalse(self.dev.get('cap_add'))
        self.assertIn('no-new-privileges:true', self.dev['security_opt'])
        self.assertFalse(self.dev.get('env_file'))
        self.assertFalse(self.dev.get('secrets'))
        self.assertTrue(set(self.dev.get('environment', {})) <= {'HOME', 'MAVEN_CONFIG', 'MAVEN_ARGS', 'MAVEN_OPTS'})
        approved = {
            'pom.xml', '.mvn-settings.xml', 'common/pom.xml', 'common/src', 'rag-service/pom.xml', 'rag-service/src',
            'docker/dev-infra/rag-workbench-build.sh', 'nacos/rag-service.yaml',
            'scripts/verification/rag-workbench-es.sh', 'scripts/verification/host-es/HostEsProbe.java',
            'scripts/verification/R01ControlProbe.java', 'sql/migrations/20261012_rag_control.sql',
        }
        bound = {Path(v['source']).resolve().relative_to(ROOT).as_posix(): v for v in self.dev['volumes']
                 if v['type'] == 'bind'}
        self.assertEqual(approved, set(bound))
        sql = 'sql/migrations/20261012_rag_control.sql'
        self.assertEqual('/workspace/' + sql, bound[sql]['target'])
        self.assertTrue(bound[sql]['read_only'])
        self.assertFalse(bound[sql]['bind']['create_host_path'])
        self.assertTrue((ROOT / sql).is_file())
        self.assertEqual(len(self.dev['volumes']), len(approved) + 3)
        self.assertEqual({'common/src', 'rag-service/src'}, {k for k, v in bound.items() if not v.get('read_only')})

    def test_default_contract_suite_and_package(self):
        script = (ROOT / 'docker/dev-infra/rag-workbench-build.sh').read_text(encoding='utf-8')
        self.assertIn('-Dtest=RagBusinessContractTest,RagLocalReplayTest,RagMemoryReplayTest,'
                      'RagOfflineScoreTest,RrfFusionTest package', script)

    def test_tools_and_build_outputs_are_separate_from_the_host(self):
        pinned = next(l.partition('=')[2] for l in (ROOT/'Dockerfile').read_text(encoding='utf-8').splitlines()
                      if l.startswith('ARG MAVEN_IMAGE='))
        self.assertEqual(pinned, self.dev['image'])
        self.assertIn('@sha256:', pinned)
        targets = {v['target'] for v in self.dev['volumes'] if v['type'] == 'volume'}
        self.assertEqual({'/workspace/rag-service/target', '/workspace/common/target', '/home/ubuntu/.m2'}, targets)
        for v in self.model['volumes'].values():
            self.assertTrue(v['name'].startswith(WORKBENCH + '_'))
            self.assertFalse(v.get('external'))


if __name__ == '__main__':
    unittest.main()
