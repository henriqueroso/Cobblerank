create table eventos (
  id bigint generated always as identity primary key,
  criado_em timestamptz not null default now(),
  jogador_uuid uuid not null,
  jogador text not null,
  tipo text not null,
  pokemon text,
  nivel int,
  shiny boolean not null default false,
  oponente text
);
alter table eventos enable row level security;
create policy "leitura publica" on eventos for select to anon using (true);
grant select on eventos to anon;
grant select, insert on eventos to service_role;

create view ranking with (security_invoker = true) as
select jogador_uuid,
  (array_agg(jogador order by criado_em desc))[1] as jogador,
  count(*) filter (where tipo = 'captura') as capturas,
  count(*) filter (where tipo = 'captura' and shiny) as shinies,
  count(*) filter (where tipo = 'vitoria_pvp') as vitorias_pvp,
  count(*) filter (where tipo = 'vitoria_npc') as vitorias_npc,
  count(*) filter (where tipo = 'vitoria_selvagem') as vitorias_selvagem
from eventos group by jogador_uuid;
grant select on ranking to anon;
