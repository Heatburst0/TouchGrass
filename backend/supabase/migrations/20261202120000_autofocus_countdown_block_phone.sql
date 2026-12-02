-- The phone's countdown notification says when auto-focus will lock the phone too.
alter table public.autofocus_countdowns
  add column block_phone boolean not null default false;
