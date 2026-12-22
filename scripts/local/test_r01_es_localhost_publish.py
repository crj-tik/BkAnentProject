"""发布器的离线状态机测试：不修改 Windows 网络，不操作 Docker。"""
import importlib.util
import unittest
from pathlib import Path
from unittest.mock import patch, call

spec = importlib.util.spec_from_file_location('r01_es_publish', Path(__file__).with_name('r01-es-localhost-publish.py'))
pub = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pub)
IP = '10.1.2.3'


class PublishTest(unittest.TestCase):
    def test_reject_unsafe_or_ambiguous_bindings(self):
        for address in ['0.0.0.0','127.0.0.1','::1','8.8.8.8','10.001.2.3','10.1.2.3/22']:
            with self.subTest(address=address), self.assertRaises((ValueError,pub.Stop)):
                pub.canonical(address)
        original = ('127.0.0.1',9200,9200,'tcp')
        approved = (IP,9200,9200,'tcp')
        pub.exact_bindings([original,approved], IP, True)
        for bindings in ([original], [approved], [original,('0.0.0.0',9200,9200,'tcp')],
                         [original,approved,('::',9200,9200,'tcp')], [original,approved,approved]):
            with self.subTest(bindings=bindings), self.assertRaises(pub.Stop):
                pub.exact_bindings(bindings,IP,True)

    def test_no_write_without_effective_firewall(self):
        with patch.object(pub.os,'name','nt'),patch.object(pub,'container',return_value=('es',False)), \
             patch.object(pub,'guard',side_effect=pub.Stop('missing rule')),patch.object(pub,'converge') as mutate:
            with self.assertRaisesRegex(pub.Stop,'missing rule'):
                pub.run('up',IP)
            mutate.assert_not_called()

    def test_unverified_new_listener_rolls_back_to_loopback(self):
        with patch.object(pub.os,'name','nt'),patch.object(pub,'container',side_effect=[('a',False),('a',False),('b',True),('c',False)]), \
             patch.object(pub,'guard'),patch.object(pub,'render',return_value={}),patch.object(pub,'identity',return_value=('cluster',{})), \
             patch.object(pub,'listeners',side_effect=[None,pub.Stop('public bind mismatch'),None]),patch.object(pub,'converge') as mutate:
            with self.assertRaisesRegex(pub.Stop,'public bind mismatch'):
                pub.run('up',IP)
            self.assertEqual([call(IP,True),call(IP,False)],mutate.call_args_list)

    def test_revert_does_not_require_firewall_or_current_dhcp_address(self):
        with patch.object(pub.os,'name','nt'),patch.object(pub,'container',side_effect=[('a',True),('b',False)]), \
             patch.object(pub,'guard',side_effect=AssertionError('rollback cannot require firewall')), \
             patch.object(pub,'render',return_value={}),patch.object(pub,'identity'),patch.object(pub,'listeners'), \
             patch.object(pub,'converge') as mutate:
            pub.run('down',IP)
            mutate.assert_called_once_with(IP,False)


if __name__=='__main__':
    unittest.main()
