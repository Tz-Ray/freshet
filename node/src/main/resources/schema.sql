create table if not exists checkpoint (
    run        text        not null,
    partition  integer     not null,
    step       integer     not null,
    digest     bytea       not null,
    state      bytea,                -- null once a later checkpoint has replaced it
    carry_from integer     not null,
    carry      double precision[],
    saved_at   timestamptz not null default now(),
    primary key (run, partition, step)
);

-- One row per gauge and checkpoint interval; flows[1] belongs to first_step.
create table if not exists gauge_flow (
    run        text    not null,
    reach      integer not null,
    first_step integer not null,
    flows      double precision[] not null,
    primary key (run, reach, first_step)
);

create table if not exists reach_summary (
    run         text             not null,
    reach       integer          not null,
    peak_flow   double precision not null,
    peak_step   integer          not null,
    flow_sum    double precision not null,
    fingerprint bigint           not null,
    primary key (run, reach)
);

create index if not exists reach_summary_by_peak on reach_summary (run, peak_flow desc, reach);
