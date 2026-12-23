# Runs without an account: the providers are imitated, so this checks our expressions and decisions, not AWS's answers.

mock_provider "aws" {
  mock_data "aws_availability_zones" {
    defaults = { names = ["zone-a", "zone-b", "zone-c"] }
  }
  mock_data "aws_iam_policy_document" {
    defaults = { json = "{}" }
  }
}

mock_provider "random" {}

variables {
  image_tag = "test"
}

run "defaults" {
  command = plan

  assert {
    condition     = length(aws_ecs_service.coordinator) == 3 && alltrue([for s in aws_ecs_service.coordinator : s.deployment_maximum_percent == 100])
    error_message = "There must be three coordinators, and never two processes for one of them."
  }
  assert {
    condition     = length(aws_vpc_security_group_ingress_rule.clients) == 0 && aws_lb.api.internal
    error_message = "Nobody may reach the API unless client_cidrs says so."
  }
  assert {
    condition     = !aws_db_instance.db.publicly_accessible && aws_db_instance.db.deletion_protection && !aws_db_instance.db.skip_final_snapshot
    error_message = "The database must be private and hard to delete by accident."
  }
}

run "refuses_the_whole_internet" {
  command = plan
  variables {
    client_cidrs = ["0.0.0.0/0"]
  }
  expect_failures = [var.client_cidrs]
}
