# One-time platform bootstrap: Terraform state bucket and the job and event queues (local state on purpose)
terraform {
  required_version = ">= 1.10"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "6.75.0"
    }
  }
}

variable "region" {
  type    = string
  default = "eu-west-2"
}

variable "local_endpoint" {
  description = "LocalStack URL for local runs; empty for real AWS"
  type        = string
  default     = ""
}

variable "state_bucket" {
  type    = string
  default = "devflow-terraform-state"
}

provider "aws" {
  region                      = var.region
  s3_use_path_style           = var.local_endpoint != ""
  skip_credentials_validation = var.local_endpoint != ""
  skip_requesting_account_id  = var.local_endpoint != ""
  skip_metadata_api_check     = var.local_endpoint != ""

  endpoints {
    s3  = var.local_endpoint
    sqs = var.local_endpoint
    sts = var.local_endpoint
  }
}

resource "aws_s3_bucket" "state" {
  bucket        = var.state_bucket
  force_destroy = var.local_endpoint != ""
}

resource "aws_s3_bucket_versioning" "state" {
  bucket = aws_s3_bucket.state.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "state" {
  bucket = aws_s3_bucket.state.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_public_access_block" "state" {
  bucket                  = aws_s3_bucket.state.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

# FIFO queues: jobs are grouped per workspace and events per job, so ordering holds where it matters
resource "aws_sqs_queue" "jobs_dlq" {
  name                      = "devflow-provisioning-jobs-dlq.fifo"
  fifo_queue                = true
  message_retention_seconds = 1209600
}

resource "aws_sqs_queue" "jobs" {
  name                       = "devflow-provisioning-jobs.fifo"
  fifo_queue                 = true
  visibility_timeout_seconds = 900
  message_retention_seconds  = 345600
  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.jobs_dlq.arn
    maxReceiveCount     = 5
  })
}

resource "aws_sqs_queue" "events_dlq" {
  name                      = "devflow-provisioning-events-dlq.fifo"
  fifo_queue                = true
  message_retention_seconds = 1209600
}

resource "aws_sqs_queue" "events" {
  name                       = "devflow-provisioning-events.fifo"
  fifo_queue                 = true
  visibility_timeout_seconds = 60
  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.events_dlq.arn
    maxReceiveCount     = 5
  })
}

# Deployments are grouped per environment, so two releases of one environment never overlap
resource "aws_sqs_queue" "deployment_jobs_dlq" {
  name                      = "devflow-deployment-jobs-dlq.fifo"
  fifo_queue                = true
  message_retention_seconds = 1209600
}

resource "aws_sqs_queue" "deployment_jobs" {
  name                       = "devflow-deployment-jobs.fifo"
  fifo_queue                 = true
  visibility_timeout_seconds = 300
  message_retention_seconds  = 345600
  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.deployment_jobs_dlq.arn
    maxReceiveCount     = 5
  })
}

resource "aws_sqs_queue" "deployment_events_dlq" {
  name                      = "devflow-deployment-events-dlq.fifo"
  fifo_queue                = true
  message_retention_seconds = 1209600
}

resource "aws_sqs_queue" "deployment_events" {
  name                       = "devflow-deployment-events.fifo"
  fifo_queue                 = true
  visibility_timeout_seconds = 60
  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.deployment_events_dlq.arn
    maxReceiveCount     = 5
  })
}

output "state_bucket" {
  value = aws_s3_bucket.state.bucket
}

output "jobs_queue_url" {
  value = aws_sqs_queue.jobs.url
}

output "events_queue_url" {
  value = aws_sqs_queue.events.url
}
