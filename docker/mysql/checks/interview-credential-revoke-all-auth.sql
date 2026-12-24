SELECT IF(
    (SELECT COUNT(*) FROM auth_permission WHERE permission_code='interview.credential.revoke.all'
      AND domain='interview' AND operation='credential.revoke.all' AND active=1 AND version>=1)=1
    AND EXISTS(SELECT 1 FROM auth_authorization_migration
      WHERE migration_id='20261224_interview_credential_revoke_all_auth'),1,0);
