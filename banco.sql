-- Pode rodar quantas vezes quiser: ele cria o que falta e ajusta o que já existe.

create table if not exists eventos (
  id bigint generated always as identity primary key,
  criado_em timestamptz not null default now(),
  jogador_uuid uuid not null,
  jogador text not null,
  tipo text not null,
  pokemon text,
  nivel int,
  shiny boolean not null default false,
  oponente text,
  categoria text,
  insignia text,
  dex int,
  primeira_vez boolean,
  detalhes jsonb
);
alter table eventos add column if not exists categoria text;
alter table eventos add column if not exists insignia text;
alter table eventos add column if not exists dex int;
alter table eventos add column if not exists primeira_vez boolean;
alter table eventos add column if not exists detalhes jsonb;
create index if not exists eventos_criado_em_idx on eventos (criado_em desc);
create index if not exists eventos_jogador_idx on eventos (jogador_uuid, criado_em desc);
create index if not exists eventos_tipo_idx on eventos (tipo, criado_em desc);
-- Evita duplicar um evento quando o mod reenvia algo que ficou pendente (id gerado no mod)
alter table eventos add column if not exists evento_id uuid;
create unique index if not exists eventos_evento_id_idx on eventos (evento_id);

create table if not exists jogadores (
  uuid uuid primary key,
  nome text not null,
  criado_em timestamptz not null default now()
);

-- Todo jogador que gerar um evento passa a existir em "jogadores" automaticamente.
-- Se ele tinha sido cadastrado antes com um UUID provisório (sem Minecraft original),
-- o cadastro provisório sem eventos é removido para não duplicar o nick.
create or replace function registrar_jogador() returns trigger
language plpgsql security definer set search_path = public as $$
begin
  delete from jogadores j
  where lower(j.nome) = lower(new.jogador) and j.uuid <> new.jogador_uuid
    and not exists (select 1 from eventos e where e.jogador_uuid = j.uuid);
  insert into jogadores (uuid, nome) values (new.jogador_uuid, new.jogador)
  on conflict (uuid) do update set nome = excluded.nome;
  return new;
end $$;
drop trigger if exists eventos_registra_jogador on eventos;
create trigger eventos_registra_jogador after insert on eventos
  for each row execute function registrar_jogador();

insert into jogadores (uuid, nome)
select distinct on (jogador_uuid) jogador_uuid, jogador from eventos order by jogador_uuid, criado_em desc
on conflict (uuid) do nothing;

drop view if exists ranking;
create view ranking with (security_invoker = true) as
select jogador_uuid,
  (array_agg(jogador order by criado_em desc))[1] as jogador,
  count(*) filter (where tipo = 'captura') as capturas,
  count(*) filter (where tipo = 'captura' and shiny) as shinies,
  count(*) filter (where tipo = 'captura' and categoria = 'lendario') as lendarios,
  count(*) filter (where tipo = 'captura' and categoria = 'ultraente') as ultraentes,
  count(*) filter (where tipo = 'captura' and categoria = 'mitico') as miticos,
  count(*) filter (where tipo = 'evolucao') as evolucoes,
  count(*) filter (where tipo = 'vitoria_npc') as vitorias_npc,
  count(*) filter (where tipo = 'vitoria_pvp') as vitorias_pvp,
  count(*) filter (where tipo = 'vitoria_selvagem') as vitorias_selvagem,
  count(*) filter (where tipo = 'vitoria_raid') as vitorias_raid,
  count(*) filter (where tipo = 'insignia') as insignias,
  count(*) filter (where tipo = 'captura' and primeira_vez) as capturas_novas,
  count(*) filter (where tipo = 'captura' and primeira_vez is not true) as capturas_repetidas,
  count(*) filter (where tipo = 'derrota_npc') as derrotas_npc,
  count(*) filter (where tipo = 'derrota_pvp') as derrotas_pvp,
  count(*) filter (where tipo = 'derrota_selvagem') as derrotas_selvagem,
  count(*) filter (where tipo = 'derrota_raid') as derrotas_raid,
  count(distinct dex) filter (where tipo in ('pokedex_visto', 'pokedex_capturado')) as pokedex_vistos,
  count(distinct dex) filter (where tipo = 'pokedex_capturado') as pokedex_capturados,
  count(distinct insignia) filter (where tipo = 'insignia' and detalhes->>'regiao' = 'kanto' and detalhes->>'tipo_item' = 'insignia') as insignias_kanto
from eventos group by jogador_uuid;

-- Permissões: o site e o público só leem; quem escreve é o mod / o servidor do site (chave secret)
alter table eventos enable row level security;
alter table jogadores enable row level security;
drop policy if exists "leitura publica" on eventos;
create policy "leitura publica" on eventos for select to anon using (true);
drop policy if exists "leitura publica" on jogadores;
create policy "leitura publica" on jogadores for select to anon using (true);
grant select on eventos, jogadores, ranking to anon;
grant select, insert on eventos to service_role;
grant select, insert, update, delete on jogadores to service_role;
grant select on ranking to service_role;

-- Tempo real: o site pode assinar novos eventos pelo Supabase Realtime
do $$ begin
  if exists (select 1 from pg_publication where pubname = 'supabase_realtime')
     and not exists (select 1 from pg_publication_tables
                     where pubname = 'supabase_realtime' and schemaname = 'public' and tablename = 'eventos') then
    alter publication supabase_realtime add table eventos;
  end if;
end $$;

-- ---------- Duplas ----------
create table if not exists duplas (
  id bigint generated always as identity primary key,
  nome text,
  jogador1 text not null,
  jogador2 text not null,
  tipo1 text,
  tipo2 text,
  criado_em timestamptz not null default now(),
  constraint duplas_jogadores_diferentes check (lower(jogador1) <> lower(jogador2))
);
create unique index if not exists duplas_jogador1_idx on duplas (lower(jogador1));
create unique index if not exists duplas_jogador2_idx on duplas (lower(jogador2));

insert into duplas (jogador1, jogador2)
select v.a, v.b
from (values ('Flowks', 'Tubarinhoo'), ('Brutulun', 'Ferdovski'), ('Hectu', 'LucasBoyDz7')) as v(a, b)
where not exists (
  select 1 from duplas d
  where lower(d.jogador1) in (lower(v.a), lower(v.b)) or lower(d.jogador2) in (lower(v.a), lower(v.b))
);

alter table duplas enable row level security;
drop policy if exists "leitura publica" on duplas;
create policy "leitura publica" on duplas for select to anon using (true);
grant select on duplas to anon;
grant select, insert, update, delete on duplas to service_role;

-- ---------- Skins enviadas pelos players (PNG em base64) ----------
-- Sem política para "anon": ninguém lê direto pela API pública, só o servidor do site (chave secret).
create table if not exists skins (
  nome_lower text primary key,
  nome text not null,
  png text not null,
  atualizado_em timestamptz not null default now()
);
alter table skins enable row level security;
grant select, insert, update, delete on skins to service_role;
