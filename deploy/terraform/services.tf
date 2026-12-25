locals {
  db_user       = "freshet"
  coordinators  = toset(["coordinator-1", "coordinator-2", "coordinator-3"])
  image         = "${aws_ecr_repository.this.repository_url}:${var.image_tag}"
  listener_port = var.certificate_arn == null ? 80 : 443

  environment = {
    FRESHET_COORDINATORS = join(",", [for c in local.coordinators : "${c}=${c}.${aws_service_discovery_private_dns_namespace.this.name}:7000:8080"])
    FRESHET_DB_URL       = "jdbc:postgresql://${aws_db_instance.db.endpoint}/${aws_db_instance.db.db_name}?sslmode=require"
    FRESHET_DB_USER      = local.db_user
  }

  # What both kinds of container have in common. Workers take their id and address from their host name.
  container = {
    name                   = "freshet"
    image                  = local.image
    essential              = true
    readonlyRootFilesystem = true
    portMappings           = [{ containerPort = 7000 }, { containerPort = 8080 }]
    linuxParameters        = { capabilities = { drop = ["ALL"] } }
    secrets                = [{ name = "FRESHET_DB_PASSWORD", valueFrom = aws_secretsmanager_secret.db.arn }]
    # Not /readyz: with a majority down no coordinator is ready, and restarting the survivors would not help.
    healthCheck = {
      command     = ["CMD", "wget", "-q", "-O", "/dev/null", "http://127.0.0.1:8080/healthz"]
      interval    = 10
      timeout     = 5
      retries     = 6
      startPeriod = 120
    }
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.this.name
        awslogs-region        = var.region
        awslogs-stream-prefix = "node"
      }
    }
  }
}

resource "aws_ecr_repository" "this" {
  name                 = var.name
  image_tag_mutability = "IMMUTABLE"
  force_delete         = true
  image_scanning_configuration { scan_on_push = true }
}

resource "aws_cloudwatch_log_group" "this" {
  name              = "/${var.name}/nodes"
  retention_in_days = var.log_retention_days
}

resource "aws_ecs_cluster" "this" {
  name = var.name
}

resource "aws_ecs_cluster_capacity_providers" "this" {
  cluster_name       = aws_ecs_cluster.this.name
  capacity_providers = ["FARGATE", "FARGATE_SPOT"]
}

# --- Coordinators: one service each, because each has a name and a log of its own.

resource "aws_service_discovery_private_dns_namespace" "this" {
  name = "${var.name}.internal"
  vpc  = aws_vpc.this.id
}

resource "aws_service_discovery_service" "coordinator" {
  for_each      = local.coordinators
  name          = each.key
  force_destroy = true

  dns_config {
    namespace_id = aws_service_discovery_private_dns_namespace.this.id
    dns_records {
      type = "A"
      ttl  = 5
    }
  }
}

resource "aws_ecs_task_definition" "coordinator" {
  for_each                 = local.coordinators
  family                   = "${var.name}-${each.key}"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 512
  memory                   = 1024
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.coordinator.arn

  # The workers below have 2 GiB, and three quarters of that is heap.
  container_definitions = jsonencode([merge(local.container, {
    command     = ["coordinator"]
    environment = [for k, v in merge(local.environment, { FRESHET_ID = each.key, FRESHET_WORKER_HEAP_MIB = "1536" }) : { name = k, value = v }]
    mountPoints = [{ sourceVolume = "raft", containerPath = "/data", readOnly = false }]
  })])

  volume {
    name = "raft"
    efs_volume_configuration {
      file_system_id     = aws_efs_file_system.raft.id
      transit_encryption = "ENABLED"
      authorization_config {
        access_point_id = aws_efs_access_point.raft[each.key].id
        iam             = "ENABLED"
      }
    }
  }
}

resource "aws_ecs_service" "coordinator" {
  for_each        = local.coordinators
  name            = each.key
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.coordinator[each.key].arn
  desired_count   = 1
  launch_type     = "FARGATE"

  # Stop the old task before starting the new one: two processes must never write the same log.
  deployment_minimum_healthy_percent = 0
  deployment_maximum_percent         = 100

  network_configuration {
    subnets         = aws_subnet.private[*].id
    security_groups = [local.sg["coordinator"]]
  }
  service_registries {
    registry_arn = aws_service_discovery_service.coordinator[each.key].arn
  }
  load_balancer {
    target_group_arn = aws_lb_target_group.api.arn
    container_name   = local.container.name
    container_port   = 8080
  }
  health_check_grace_period_seconds = 180

  depends_on = [aws_lb_listener.api, aws_efs_mount_target.raft, aws_efs_file_system_policy.raft, aws_vpc_endpoint.interface]
}

# --- Workers: interchangeable, and expected to disappear at any moment. That is what Spot sells at a discount.

resource "aws_ecs_task_definition" "worker" {
  family                   = "${var.name}-worker"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 1024
  memory                   = 2048
  execution_role_arn       = aws_iam_role.execution.arn

  container_definitions = jsonencode([merge(local.container, {
    command     = ["worker"]
    environment = [for k, v in local.environment : { name = k, value = v }]
  })])
}

resource "aws_ecs_service" "worker" {
  name            = "worker"
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.worker.arn
  desired_count   = var.workers

  capacity_provider_strategy {
    capacity_provider = "FARGATE_SPOT"
    weight            = 1
  }
  network_configuration {
    subnets         = aws_subnet.private[*].id
    security_groups = [local.sg["worker"]]
  }

  depends_on = [aws_ecs_cluster_capacity_providers.this, aws_vpc_endpoint.interface]
}

# --- The way in.

resource "aws_lb" "api" {
  name                       = var.name
  internal                   = true
  load_balancer_type         = "application"
  subnets                    = aws_subnet.private[*].id
  security_groups            = [local.sg["clients"]]
  drop_invalid_header_fields = true
}

resource "aws_lb_target_group" "api" {
  name                 = var.name
  vpc_id               = aws_vpc.this.id
  target_type          = "ip"
  protocol             = "HTTP"
  port                 = 8080
  deregistration_delay = 10

  health_check {
    path                = "/healthz"
    interval            = 10
    timeout             = 6
    healthy_threshold   = 2
    unhealthy_threshold = 5
  }
}

resource "aws_lb_listener" "api" {
  load_balancer_arn = aws_lb.api.arn
  port              = local.listener_port
  protocol          = var.certificate_arn == null ? "HTTP" : "HTTPS"
  certificate_arn   = var.certificate_arn
  ssl_policy        = var.certificate_arn == null ? null : "ELBSecurityPolicy-TLS13-1-2-2021-06"

  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.api.arn
  }
}
