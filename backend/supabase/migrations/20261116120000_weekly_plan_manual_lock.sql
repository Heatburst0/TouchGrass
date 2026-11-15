-- Locks are explicit and expire once; old committed rows remain editable until locked again.
alter table public.weekly_plans add column locked_until timestamptz;

create or replace function public.weekly_plans_guard()
returns trigger
language plpgsql
as $$
begin
  if tg_op = 'DELETE' then
    if old.committed and now() < old.locked_until then
      raise exception 'a locked weekly plan cannot be deleted';
    end if;
    return old;
  end if;
  if now() < old.locked_until then
    if new.locked_until is null or new.locked_until < old.locked_until then
      raise exception 'a weekly plan lock cannot be shortened or cleared';
    end if;
    if old.committed and not new.committed then
      raise exception 'a locked weekly plan cannot be un-committed';
    end if;
  end if;
  return new;
end;
$$;
