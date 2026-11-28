create table public.autofocus_countdowns (
  user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
  device_id text not null,
  target_id uuid,
  label text,
  focus_min int,
  ends_at timestamptz not null,
  skip_requested_at timestamptz,
  updated_at timestamptz not null default now(),
  primary key (user_id, device_id)
);
alter table public.autofocus_countdowns enable row level security;
create policy "own autofocus_countdowns" on public.autofocus_countdowns for all
  using (user_id = auth.uid()) with check (user_id = auth.uid());
alter publication supabase_realtime add table public.autofocus_countdowns;

create table public.autofocus_events (
  id bigint generated always as identity primary key,
  user_id uuid not null default auth.uid() references auth.users(id) on delete cascade,
  device_id text,
  target_id uuid,
  label text,
  kind text not null check (kind in ('auto_started', 'started_now', 'skipped')),
  at timestamptz not null default now()
);
alter table public.autofocus_events enable row level security;
create policy "read own autofocus_events" on public.autofocus_events for select
  using (user_id = auth.uid());
create policy "insert own autofocus_events" on public.autofocus_events for insert
  with check (user_id = auth.uid());
create index autofocus_events_user_at on public.autofocus_events (user_id, at desc);
