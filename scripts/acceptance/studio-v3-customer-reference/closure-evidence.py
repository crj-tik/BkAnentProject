"""只判真实 H2 原记录、原两域关闭回执与实际转交后的 SDK 拒绝。"""
import json,sys
from pathlib import Path
e=json.loads(Path(sys.argv[1]).read_text())
assert e['studioRunCount']==e['originalRunCount']==e['goalCount']==1
assert len(e['matchRows'])==len(e['agentClosureRows'])==len(e['domainClosureRows'])==len(e['boundProject'])==1
m,a,d,p=({k.lower():v for k,v in e[key][0].items()} for key in ('matchRows','agentClosureRows','domainClosureRows','boundProject'))
assert a['source_run_id']==d['source_run_id']==m['run_id']
assert a['session_id']==d['session_id']==m['session_id']
assert a['state']=='COMPLETED' and a['committed_demand_version']==d['demand_version']
assert d['demand_version'] in (d['baseline_version'],d['baseline_version']+1)
assert p['relation_id']==100 and p['relation_version']==1
assert e['projectTransferReplay']=='PERMISSION_DENIED' and e['otherProjectUnchanged'] is True
print('PASS actual persisted same project/work/run, one formal profile revision receipt, actual transfer denies replay; other project unchanged')
