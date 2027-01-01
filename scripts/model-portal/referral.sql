-- Run once as the Sub2 DB owner. go_ref_api has no table permissions.
BEGIN;
SET LOCAL lock_timeout='1s';
CREATE SCHEMA go_ref;
REVOKE ALL ON SCHEMA go_ref FROM PUBLIC;
ALTER DEFAULT PRIVILEGES IN SCHEMA go_ref REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
CREATE TABLE go_ref.member (
  uid bigint PRIMARY KEY REFERENCES public.users(id),
  code text UNIQUE NOT NULL CHECK(code ~ '^[A-Z0-9]{12}$'),
  parent bigint REFERENCES go_ref.member(uid),
  bound_at timestamptz,
  CHECK (uid <> parent AND (parent IS NULL) = (bound_at IS NULL))
);
CREATE INDEX ref_parent ON go_ref.member(parent) WHERE parent IS NOT NULL;
-- One external transaction and one native credit each map to at most one event.
-- Only a reconciled, already credited/debited cash amount can cause a reward.
CREATE TABLE go_ref.entry (
  rid bigint PRIMARY KEY REFERENCES public.redeem_codes(id),
  ref text UNIQUE NOT NULL CHECK(ref ~ '^[a-f0-9]{64}$'),
  reversal_of text REFERENCES go_ref.entry(ref),
  payee bigint NOT NULL REFERENCES go_ref.member(uid),
  payer bigint NOT NULL REFERENCES go_ref.member(uid),
  principal numeric(20,8) NOT NULL,
  delta numeric(20,8) NOT NULL,
  invalidated_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  CHECK (payee <> payer AND (reversal_of IS NULL AND principal > 0 AND delta >= 0
    OR reversal_of IS NOT NULL AND principal < 0 AND delta <= 0))
);
CREATE INDEX ref_history ON go_ref.entry(payee,created_at DESC);
CREATE INDEX ref_refunds ON go_ref.entry(reversal_of) WHERE reversal_of IS NOT NULL;
CREATE FUNCTION go_ref.eligible(account bigint) RETURNS boolean LANGUAGE sql STABLE AS $$
 SELECT NOT EXISTS (SELECT 1 FROM public.redeem_codes WHERE used_by=account AND type='admin_balance' AND status='used' AND value>0)
 AND NOT EXISTS (SELECT 1 FROM public.payment_orders WHERE user_id=account AND lower(order_type)='balance' AND paid_at IS NOT NULL)
$$;
CREATE FUNCTION go_ref.panel(account bigint, invitation text DEFAULT NULL) RETURNS jsonb
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog,pg_temp AS $$
DECLARE m go_ref.member; sponsor bigint; result jsonb;
BEGIN
 IF NOT EXISTS (SELECT 1 FROM public.users WHERE id=account AND status='active' AND role='user' AND deleted_at IS NULL) THEN
  RETURN NULL;
 END IF;
 IF invitation IS NOT NULL THEN
  IF invitation !~ '^[A-Z0-9]{12}$' THEN RETURN NULL; END IF;
  -- Serialize only link changes. This closes concurrent A→B / B→A races.
  PERFORM pg_advisory_xact_lock(1129,10);
 END IF;
 SELECT * INTO m FROM go_ref.member WHERE uid=account;
 IF NOT FOUND THEN
  INSERT INTO go_ref.member(uid,code) VALUES(account,upper(substr(replace(gen_random_uuid()::text,'-',''),1,12)))
  ON CONFLICT(uid) DO NOTHING;
  SELECT * INTO STRICT m FROM go_ref.member WHERE uid=account;
 END IF;
 IF invitation IS NOT NULL THEN
  SELECT a.uid INTO sponsor FROM go_ref.member a JOIN public.users u ON a.uid=u.id
    WHERE a.code=invitation AND u.status='active' AND u.deleted_at IS NULL AND u.role='user';
  IF sponsor IS NULL OR sponsor=account THEN RETURN NULL; END IF;
  IF m.parent=sponsor THEN RETURN '{"ok":true}'::jsonb; END IF;
  IF m.parent IS NOT NULL OR NOT go_ref.eligible(account) OR EXISTS (
    WITH RECURSIVE chain(uid) AS (SELECT sponsor UNION SELECT a.parent FROM go_ref.member a JOIN chain c ON a.uid=c.uid WHERE a.parent IS NOT NULL)
    SELECT 1 FROM chain WHERE uid=account
  ) THEN RETURN NULL; END IF;
  UPDATE go_ref.member SET parent=sponsor,bound_at=clock_timestamp() WHERE uid=account AND parent IS NULL;
  IF NOT FOUND THEN RETURN NULL; END IF;
  RETURN '{"ok":true}'::jsonb;
 END IF;
 SELECT jsonb_build_object('ok',true,'code',m.code,'bound',m.parent IS NOT NULL,
    'can_bind',m.parent IS NULL AND go_ref.eligible(account),
    'count',(SELECT count(*) FROM go_ref.member WHERE parent=account),
    'total',coalesce(sum(delta),0)::text,
    'history',coalesce((SELECT jsonb_agg(jsonb_build_object('at',x.created_at,'amount',x.delta::text,'refund',x.reversal_of IS NOT NULL) ORDER BY x.created_at DESC,x.rid DESC)
      FROM (SELECT * FROM go_ref.entry WHERE payee=account ORDER BY created_at DESC,rid DESC LIMIT 20) x),'[]'::jsonb))
 INTO result FROM go_ref.entry WHERE payee=account;
 RETURN result;
END $$;
-- Private settlement. No amount or account comes from an API caller.
CREATE FUNCTION go_ref.apply(receipt bigint, transaction_hash text, original_hash text DEFAULT NULL, verified_user bigint DEFAULT NULL, verified_principal numeric DEFAULT NULL)
RETURNS text LANGUAGE plpgsql SET search_path = pg_catalog,pg_temp AS $$
DECLARE r public.redeem_codes; m go_ref.member; p go_ref.entry; previous go_ref.entry;
 net numeric; earned numeric; reward numeric;
BEGIN
 PERFORM pg_advisory_xact_lock(1129,11);
 IF EXISTS (SELECT 1 FROM public.settings WHERE key IN ('affiliate_enabled','affiliate_admin_recharge_enabled')
   AND lower(value) NOT IN ('false','0')) THEN RETURN 'native_rebate_enabled'; END IF;
 IF transaction_hash IS NULL OR transaction_hash !~ '^[a-f0-9]{64}$' THEN RETURN 'invalid'; END IF;
 SELECT * INTO previous FROM go_ref.entry WHERE rid=receipt OR ref=transaction_hash LIMIT 1;
 IF FOUND THEN
   IF previous.rid=receipt AND previous.ref=transaction_hash AND previous.reversal_of IS NOT DISTINCT FROM original_hash THEN RETURN 'duplicate'; END IF;
   RETURN 'conflict';
 END IF;
 SELECT * INTO r FROM public.redeem_codes WHERE id=receipt AND type='admin_balance' AND status='used'
  AND used_at IS NOT NULL AND used_at <= clock_timestamp() AND value<>0 AND value NOT IN ('NaN','Infinity','-Infinity') FOR SHARE;
 IF NOT FOUND OR (r.value>0) <> (original_hash IS NULL) THEN RETURN 'invalid'; END IF;
 -- Re-check the operator marker on the locked native row. Reconciliation cannot
 -- race edits to the notes, reuse a ref, or turn an arbitrary grant into payment.
 IF EXISTS (SELECT 1 FROM public.redeem_codes c WHERE c.id<>receipt AND c.type='admin_balance'
   AND c.status='used' AND c.notes ~ '^GO-(PAY:[0-9]{16,40}|REFUND:[0-9]{16,40}:[0-9]{16,40})$'
   AND encode(sha256(convert_to('alipay:'||split_part(c.notes,':',2),'UTF8')),'hex')=transaction_hash)
 THEN RETURN 'conflict'; END IF;
 IF verified_user IS NOT NULL OR verified_principal IS NOT NULL THEN
   IF verified_user IS DISTINCT FROM r.used_by OR verified_principal IS DISTINCT FROM r.value
     OR coalesce(r.notes,'')<>'' THEN RETURN 'verification_mismatch'; END IF;
 ELSE
   IF r.notes IS NULL OR NOT ((r.value>0 AND r.notes ~ '^GO-PAY:[0-9]{16,40}$')
     OR (r.value<0 AND r.notes ~ '^GO-REFUND:[0-9]{16,40}:[0-9]{16,40}$'))
     OR encode(sha256(convert_to('alipay:'||split_part(r.notes,':',2),'UTF8')),'hex') IS DISTINCT FROM transaction_hash
     OR (r.value<0 AND encode(sha256(convert_to('alipay:'||split_part(r.notes,':',3),'UTF8')),'hex') IS DISTINCT FROM original_hash)
   THEN RETURN 'verification_mismatch'; END IF;
 END IF;
 SELECT * INTO m FROM go_ref.member WHERE uid=r.used_by AND parent IS NOT NULL AND bound_at<=r.used_at AND bound_at<=r.created_at FOR SHARE;
 IF NOT FOUND THEN RETURN 'unbound'; END IF;
 IF original_hash IS NULL THEN
  IF NOT EXISTS (SELECT 1 FROM public.users WHERE id=r.used_by AND deleted_at IS NULL AND status='active' AND role='user') THEN RETURN 'inactive'; END IF;
  reward:=round(r.value/10,8);
 ELSE
  SELECT * INTO p FROM go_ref.entry WHERE ref=original_hash AND reversal_of IS NULL AND payer=r.used_by AND payee=m.parent FOR UPDATE;
  IF NOT FOUND THEN RETURN 'unmatched'; END IF;
  SELECT sum(principal)+r.value,sum(delta) INTO net,earned FROM go_ref.entry WHERE ref=original_hash OR reversal_of=original_hash;
  IF net<0 THEN RETURN 'excess'; END IF;
  reward:=round(net/10,8)-earned;
 END IF;
 UPDATE public.users SET balance=balance+reward,updated_at=clock_timestamp()
 WHERE id=m.parent AND role='user' AND (reward<=0 OR (status='active' AND deleted_at IS NULL));
 IF NOT FOUND THEN RETURN 'inactive'; END IF;
 INSERT INTO go_ref.entry(rid,ref,reversal_of,payee,payer,principal,delta)
 VALUES(receipt,transaction_hash,original_hash,m.parent,r.used_by,r.value,reward);
 RETURN 'applied';
END $$;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA go_ref FROM PUBLIC;
GRANT USAGE ON SCHEMA go_ref TO go_ref_api;
GRANT EXECUTE ON FUNCTION go_ref.panel(bigint,text) TO go_ref_api;
COMMIT;
