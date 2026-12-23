# Freshet on AWS

**Validated, never applied.** `terraform validate` passes and the plan is tested against imitated providers. Nobody has run
this against a real account, so expect to find something.

It creates a VPC with private subnets in three zones and no way to or from the internet, three coordinators and four workers
on ECS Fargate, RDS for PostgreSQL, EFS for the Raft logs, a password in Secrets Manager, logs in CloudWatch, and an internal
load balancer.

**Why ECS Fargate and not EKS.** An EKS control plane alone costs $73 a month, before any machine, which is nearly half of
everything below. Freshet needs only what ECS already has: a fixed name and a lasting volume per coordinator, and
interchangeable workers that may vanish, which is exactly what Fargate Spot sells at a third of the price.

## Use

```sh
tag=$(git rev-parse --short HEAD)
terraform init
terraform apply -var image_tag=$tag -target=aws_ecr_repository.this     # the registry first
repo=$(terraform output -raw repository)
aws ecr get-login-password | docker login --username AWS --password-stdin "${repo%/*}"
docker build --platform linux/amd64 -t "$repo:$tag" ../.. && docker push "$repo:$tag"
terraform apply -var image_tag=$tag -var 'client_cidrs=["10.0.0.0/16"]'
```

The API is reachable only from `client_cidrs`. Connecting such a network, by VPN or peering, is up to you.

## Cost

About **$160 a month** left running, or **$116** with `-var workers=0`, which loses nothing. List prices for us-east-1 in
December 2026, 730 hours, before tax and free tiers:

| | $/month |
|---|---|
| 3 coordinators, 0.5 vCPU and 1 GB each | 54 |
| 4 workers, 1 vCPU and 2 GB each, on Spot. The Spot price moves; without Spot this is 144 | 45 |
| 4 VPC endpoints in one zone. A NAT gateway would cost about the same and open a way out | 29 |
| Load balancer, nearly idle | 16 |
| PostgreSQL, db.t4g.micro in one zone, 20 GB | 14 |
| EFS, registry, secret, DNS zone, 1 GB of logs | 3 |

Not included: traffic between zones at $0.01 per GB each way, which long runs with many partitions will add to, and whatever
connects `client_cidrs`.

What is cheap here is also what gives way first. The database runs in one zone (`db_multi_az`), and so do the VPC endpoints
(`endpoint_zones`): if that zone fails, running tasks go on but none can start. db.t4g.micro is enough to try things out, not
for large basins.

## Removing it

```sh
terraform apply -var image_tag=$tag -var protect_data=false    # otherwise the database refuses
terraform destroy -var image_tag=$tag
```

This deletes all results and all images. The password's secret stays recoverable for seven days, then goes too. With
`protect_data` left on, `destroy` stops at the database.

## Known limits

- Nodes use the database's main user. It owns only this database, but a separate role would be better.
- Connections to PostgreSQL are encrypted, but the server's certificate is not checked.
- State is local and contains no password. Set up a backend before a second person works on this.
- After raising `db_password_version`, redeploy the services: they read the password only when they start.
