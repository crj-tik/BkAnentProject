"""独立核对实际 Graph H2、原 Auth 与 Listing 业务计数和 V3 独立 scope 行。"""
import hashlib,json,sys
from pathlib import Path
p=Path(sys.argv[1]);e=json.loads(p.read_text());g=e['supervisor'];x=json.loads(p.with_name('scope-expected.json').read_text())
assert e['listingCount']==1 and e['applicationCount']==e['reviewCount']==g['submissionGrants']==0
assert g['genericA2aInvocations']==0 and g['approvalClaims']==[] and g['authBindings']>=4
scopes=g['scopeRows'];assoc=g['runAssociations']
assert len(scopes)==3 and all(s['kind']=='V3_RUN_SCOPE' for s in scopes),scopes
assert sum(s['work_id']==x['unknownWork'] for s in scopes)==1
assert sum(s['work_id']==x['readWork'] for s in scopes)==2
assert not any(s['work_id']==x['legacyWork'] for s in scopes)
assert {a['run_id'] for a in assoc if a['work_id']==x['unknownWork']}=={x['unknownRun']}
assert {a['run_id'] for a in assoc if a['work_id']==x['readWork']}=={x['readRun'],x['newRun']}
assert {a['run_id'] for a in assoc if a['work_id']==x['legacyWork']}=={x['legacyRun']}
assert all(c['capability_id'].startswith('control:') for c in g['calls']),g['calls']
all_runs={x['unknownRun'],x['readRun'],x['newRun'],x['legacyRun']}
assert {v['taskId'] for v in g['checkpoints']}==all_runs
for r in (x['unknownRun'],x['newRun'],x['legacyRun']):
    nodes=[c for c in g['checkpoints'] if c['taskId']==r]
    assert nodes[-1]['status']=='WAITING_USER_INPUT' and sum(c['node']=='WaitInput' for c in nodes)>=(2 if r==x['unknownRun'] else 1),nodes
    assert nodes[-1]['node']=='PauseInput'
assert any(c['taskId']==x['readRun'] and c['status']=='COMPLETED' for c in g['checkpoints'])
checks=g['admissionChecks']
assert {c['runId'] for c in checks}=={x['unknownRun'],x['newRun']}
assert all(all(c[k] is True for k in ('exactOriginal','deniedChangedVersion','deniedChangedWork','deniedEmptyContext','deniedChangedPolicy')) for c in checks)
offer=g['modelOfferings'];legacy_alias='a2a_'+hashlib.sha256(b'a2a:listing-agent').hexdigest()[:24]
assert x['unknownRun'] not in offer and x['newRun'] not in offer,(x,offer)
assert any(legacy_alias in round for round in offer[x['legacyRun']]),offer
assert all(legacy_alias not in round for r,rounds in offer.items() if r!=x['legacyRun'] for round in rounds)
print('PASS real graph: 3 independent V3 scope rows, same-run wait continuation, 0 domain dispatch, 0 writes, original V1 eligible catalogue preserved')
