# Private subnets only. There is no internet gateway: tasks reach AWS through VPC endpoints and nothing else.

data "aws_availability_zones" "available" {
  state = "available"
  filter {
    name   = "opt-in-status"
    values = ["opt-in-not-required"]
  }
}

resource "aws_vpc" "this" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true # workers tell each other their host names
  tags                 = { Name = var.name }
}

resource "aws_subnet" "private" {
  count             = 3
  vpc_id            = aws_vpc.this.id
  availability_zone = data.aws_availability_zones.available.names[count.index]
  cidr_block        = cidrsubnet(var.vpc_cidr, 4, count.index)
  tags              = { Name = "${var.name}-private-${count.index}" }
}

resource "aws_route_table" "private" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.name}-private" }
}

resource "aws_route_table_association" "private" {
  count          = length(aws_subnet.private)
  subnet_id      = aws_subnet.private[count.index].id
  route_table_id = aws_route_table.private.id
}

# Image layers come from S3. This kind of endpoint is free.
resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${var.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.private.id]
  tags              = { Name = "${var.name}-s3" }
}

resource "aws_vpc_endpoint" "interface" {
  for_each            = toset(["ecr.api", "ecr.dkr", "logs", "secretsmanager"])
  vpc_id              = aws_vpc.this.id
  service_name        = "com.amazonaws.${var.region}.${each.key}"
  vpc_endpoint_type   = "Interface"
  private_dns_enabled = true
  subnet_ids          = slice(aws_subnet.private[*].id, 0, var.endpoint_zones)
  security_group_ids  = [aws_security_group.this["endpoints"].id]
  tags                = { Name = "${var.name}-${each.key}" }
}

# --- Who may talk to whom.

resource "aws_security_group" "this" {
  for_each = {
    clients     = "Load balancer in front of the coordinators"
    coordinator = "Coordinators"
    worker      = "Workers"
    database    = "PostgreSQL"
    files       = "Raft logs on EFS"
    endpoints   = "AWS services"
  }
  name_prefix = "${var.name}-${each.key}-"
  description = each.value
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name}-${each.key}" }

  lifecycle { create_before_destroy = true }
}

locals {
  # from, to, port
  flows = [
    ["clients", "coordinator", 8080],
    ["coordinator", "coordinator", 7000],
    ["coordinator", "coordinator", 8080],
    ["coordinator", "worker", 7000],
    ["worker", "coordinator", 7000],
    ["worker", "worker", 7000],
    ["coordinator", "database", 5432],
    ["worker", "database", 5432],
    ["coordinator", "files", 2049],
    ["coordinator", "endpoints", 443],
    ["worker", "endpoints", 443],
  ]
  flow_map = { for f in local.flows : join("-", f) => { from = f[0], to = f[1], port = f[2] } }
  sg       = { for name, group in aws_security_group.this : name => group.id }
}

resource "aws_vpc_security_group_egress_rule" "flow" {
  for_each                     = local.flow_map
  security_group_id            = local.sg[each.value.from]
  referenced_security_group_id = local.sg[each.value.to]
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}

resource "aws_vpc_security_group_ingress_rule" "flow" {
  for_each                     = local.flow_map
  security_group_id            = local.sg[each.value.to]
  referenced_security_group_id = local.sg[each.value.from]
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
}

resource "aws_vpc_security_group_egress_rule" "s3" {
  for_each          = toset(["coordinator", "worker"])
  security_group_id = local.sg[each.key]
  prefix_list_id    = aws_vpc_endpoint.s3.prefix_list_id
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}

resource "aws_vpc_security_group_ingress_rule" "clients" {
  for_each          = var.client_cidrs
  security_group_id = local.sg["clients"]
  cidr_ipv4         = each.key
  ip_protocol       = "tcp"
  from_port         = local.listener_port
  to_port           = local.listener_port
}
