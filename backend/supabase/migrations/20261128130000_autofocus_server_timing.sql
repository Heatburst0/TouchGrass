-- Agent writes durations; server timing never depends on the laptop clock.
alter table public.autofocus_countdowns
  add column remaining_secs int,
  add column server_written_at timestamptz not null default now(),
  add column alive_at timestamptz not null default now();

create function public.stamp_autofocus_countdown() returns trigger
language plpgsql set search_path = public as $$
begin
  -- A phone skip must not renew the laptop heartbeat or restart its timer.
  if TG_OP = 'INSERT' then
    NEW.server_written_at := now();
    NEW.alive_at := now();
  elsif NEW.updated_at is distinct from OLD.updated_at
     or NEW.alive_at is distinct from OLD.alive_at then
    NEW.server_written_at := now();
    NEW.alive_at := now();
  else
    NEW.server_written_at := OLD.server_written_at;
    NEW.alive_at := OLD.alive_at;
  end if;
  return NEW;
end;
$$;
create trigger stamp_autofocus_countdown before insert or update
on public.autofocus_countdowns for each row execute function public.stamp_autofocus_countdown();
