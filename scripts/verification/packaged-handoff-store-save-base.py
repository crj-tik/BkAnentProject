"""只用隔离 Gateway 的真实门店经纪和在售普通 SAVE。"""
import runpy
import json
import os
import time
from urllib import request as http
from pathlib import Path
import sys
from packaged_live_sale_probe import save
outer=sys.argv[:]
_,port,password,result_file,listing_port,marketing_port,agent_port=outer
try:
    sys.argv=[outer[0],port,'store-save',password]
    base=runpy.run_path(str(Path(__file__).with_name('packaged-signing-draft-day-store-probe.py')))
finally:
    sys.argv=outer
call,login=base['call'],base['login']
local=http.build_opener(http.ProxyHandler({}))
until=time.monotonic()+165
while True:
    try:
        call('/auth/health')
        for service,path in ((listing_port,'/listings/health'),(marketing_port,'/marketing/health'),(agent_port,'/agent/health')):
            with local.open(f'http://127.0.0.1:{service}{path}',timeout=3) as ready:
                assert ready.status==200
        org=login('pilot-admin')
        break
    except (OSError,AssertionError,ValueError,KeyError):
        if time.monotonic()>=until: raise
        time.sleep(.6)
stage=os.getenv('BK_STORE_SAVE_TEST_STAGE','prepare')
if stage!='prepare':
    stored=json.loads(Path(result_file).read_text())
    route='/agent/supervisor/marketing-draft-runs/'+stored['runId']+'/commands'
    command=stored['operation']
    owner=login('pilot-agent')
    if stage=='edit':
        draft={k:stored[k] for k in ('contentId','revision','contentHash')}
        revised=call(route,{**command,'requestId':'actual-store-edit','body':'合成在售文案二版','expectedDraft':draft},owner)
        assert revised['status']=='SAVED' and revised['draft']['ref']['revision']==2
        assert revised['draft']['ref']['contentId']==draft['contentId'] and revised['draft']['ref']['contentHash']!=draft['contentHash']
        call(route,{**command,'requestId':'actual-store-edit','body':'错稿不得复用','expectedDraft':draft},owner,expected=409)
    elif stage=='move-replay':
        switched=call('/auth/authorization/organizations/881/members/103/organization',{'targetOrgId':882},org,method='PUT')
        assert switched['eventId']
        result=call(route,command,login('pilot-agent'))
        assert result['status']=='SAVED' and result['draft']['ref']['revision']==1
        call(route.removesuffix('/commands'),token=login('pilot-other'),expected=404)
    else:
        raise AssertionError('未知隔离阶段')
    sys.exit(0)
call('/auth/authorization/organizations/881/members',{'userId':103,'primary':True},org)
owner,foreign,reviewer=map(login,('pilot-agent','pilot-other','pilot-review'))
if os.getenv('BK_HANDOFF_HR_RUNTIME_DEFAULT_OFF')=='1':
    profile=call('/customers',{'profileType':'CUSTOMER','name':'隔离默认关普通建档','mobile':'00000000044'},owner)
    assert call('/customers/'+str(profile['id']),token=owner)['profile']['id']==profile['id']
until=time.monotonic()+45
while True:
    try:
        call('/agent/supervisor/marketing-draft-runs/isolated-store-save-readiness',token=owner,expected=404)
        break
    except (OSError,AssertionError,ValueError):
        if time.monotonic()>=until: raise
        time.sleep(.6)
listing=call('/listings',{'ownerCustomerId':70001,'requestId':'store-save-source','title':'隔离在售房源',
  'address':'合成地址','communityName':'合成小区','districtCode':'440106','layout':'3室2厅','area':100,'totalPrice':100, 'projectName':'packaged-handoff-store-save-base合成项目','projectAddress':'packaged-handoff-store-save-base合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('store-save-source')},owner)
root=f"/listings/{listing['id']}/listing-applications"
created=call(root,{'requestId':'store-save-listing-submit','expectedVersion':0},owner)
approved=call(root+'/'+created['applicationId']+'/review',{'requestId':'store-save-listing-approve',
  'expectedSubmittedVersion':0,'decision':'APPROVE'},reviewer)
assert approved['listingStatus']=='ON_SALE'
rows=call('/listings/business/v1/marketing-candidates',{},owner)['items']
ref,=(row['listingRef'] for row in rows if row['listingRef']['sourceId']==str(listing['id']))
def request(method,path,data=None,token=None,expected=200):
    return call(path,data,token,method=method,expected=expected)
save(request,owner,foreign,ref,result_file)
