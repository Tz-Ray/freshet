# --- PostgreSQL: checkpoints and results.

ephemeral "random_password" "db" {
  length  = 32
  special = false
}

resource "aws_secretsmanager_secret" "db" {
  name_prefix             = "${var.name}-db-"
  description             = "Password of the PostgreSQL user ${local.db_user}"
  recovery_window_in_days = 7
}

resource "aws_secretsmanager_secret_version" "db" {
  secret_id                = aws_secretsmanager_secret.db.id
  secret_string_wo         = ephemeral.random_password.db.result
  secret_string_wo_version = var.db_password_version
}

# Read back rather than reused, so that the database always gets what the secret holds, even after a half-finished apply.
ephemeral "aws_secretsmanager_secret_version" "db" {
  secret_id = aws_secretsmanager_secret_version.db.secret_id
}

resource "aws_db_subnet_group" "db" {
  name_prefix = "${var.name}-"
  subnet_ids  = aws_subnet.private[*].id
}

resource "aws_db_instance" "db" {
  identifier_prefix          = "${var.name}-"
  engine                     = "postgres"
  engine_version             = "17"
  instance_class             = var.db_instance_class
  multi_az                   = var.db_multi_az
  storage_type               = "gp3"
  allocated_storage          = 20
  max_allocated_storage      = 100
  storage_encrypted          = true
  db_name                    = "freshet"
  username                   = local.db_user
  password_wo                = ephemeral.aws_secretsmanager_secret_version.db.secret_string
  password_wo_version        = var.db_password_version
  db_subnet_group_name       = aws_db_subnet_group.db.name
  vpc_security_group_ids     = [local.sg["database"]]
  publicly_accessible        = false
  backup_retention_period    = 7
  auto_minor_version_upgrade = true
  copy_tags_to_snapshot      = true
  deletion_protection        = var.protect_data
  skip_final_snapshot        = !var.protect_data
  final_snapshot_identifier  = "${var.name}-final"
}

# --- EFS: each coordinator's Raft log. A replaced task finds its log again, in any zone, which EBS cannot offer on Fargate.

resource "aws_efs_file_system" "raft" {
  encrypted       = true
  throughput_mode = "elastic"
  tags            = { Name = "${var.name}-raft" }
}

resource "aws_efs_mount_target" "raft" {
  count           = length(aws_subnet.private)
  file_system_id  = aws_efs_file_system.raft.id
  subnet_id       = aws_subnet.private[count.index].id
  security_groups = [local.sg["files"]]
}

resource "aws_efs_access_point" "raft" {
  for_each       = local.coordinators
  file_system_id = aws_efs_file_system.raft.id
  tags           = { Name = "${var.name}-${each.key}" }

  posix_user {
    uid = 10001
    gid = 10001
  }
  root_directory {
    path = "/${each.key}"
    creation_info {
      owner_uid   = 10001
      owner_gid   = 10001
      permissions = "0700"
    }
  }
}

data "aws_iam_policy_document" "raft" {
  statement {
    actions   = ["elasticfilesystem:ClientMount", "elasticfilesystem:ClientWrite"]
    resources = [aws_efs_file_system.raft.arn]
    principals {
      type        = "AWS"
      identifiers = [aws_iam_role.coordinator.arn]
    }
    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["true"]
    }
    condition {
      test     = "StringEquals"
      variable = "elasticfilesystem:AccessPointArn"
      values   = values(aws_efs_access_point.raft)[*].arn
    }
  }
}

resource "aws_efs_file_system_policy" "raft" {
  file_system_id = aws_efs_file_system.raft.id
  policy         = data.aws_iam_policy_document.raft.json
}
