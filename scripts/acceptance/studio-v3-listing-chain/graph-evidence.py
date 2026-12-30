"""独立查验停机后真实持久行数、状态与调用轨迹，不采用模型答复。"""
import json,os,sys
from pathlib import Path
e=json.loads(Path(sys.argv[1]).read_text());g=e['supervisor'];mode=os.environ.get('BK_V3_LISTING_GRAPH_MODE','gate')
assert e['listingCount']==1
assert g['authBindings']>=1
nodes={c['node'] for c in g['checkpoints']}
assert {'PrepareContext','Model','Dispatch','GuardCall','ApprovalGate'}<=nodes,nodes
assert g['calls'] and all(c['capability_id']=='local:studioListingApplicationSubmit' for c in g['calls'])
states={c['status'] for c in g['checkpoints']}
if mode=='direct':
    assert e['applicationCount']==e['reviewCount']==g['submissionGrants']==1
    assert len(e['reviewed'])==1 and e['reviewed'][0]['listing_status']=='ON_SALE'
    assert 'WAITING_USER_APPROVAL' not in states and 'COMPLETED' in states
    assert g['approvalClaims']==[] and len(g['calls'])==1 and g['calls'][0]['status']=='COMPLETED'
else:
    assert e['applicationCount']==e['reviewCount']==g['submissionGrants']==0
    assert 'WAITING_USER_APPROVAL' in states and 'PauseApproval' in nodes and 'CANCELED' in states
    assert len(g['approvalClaims'])==1 and g['approvalClaims'][0]['decision_status']=='COMPLETED'
    assert len(g['calls'])==1 and g['calls'][0]['status']=='REJECTED'
print('PASS durable graph checkpoints, actual Auth bindings, original call ledger and domain counts:',mode,sorted(nodes),sorted(states),g['authBindings'],g['submissionGrants'],e['applicationCount'],e['reviewCount'])
