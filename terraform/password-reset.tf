data "aws_caller_identity" "current" {}

locals {
  home_oidc_issuer = "oidc.home.ruchij.com"
}

resource "aws_iam_role" "password_reset" {
  name = "video-downloader-batch-ses"

  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect = "Allow"
      Principal = {
        Federated = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:oidc-provider/${local.home_oidc_issuer}"
      }
      Action = "sts:AssumeRoleWithWebIdentity"
      Condition = {
        StringEquals = {
          "${local.home_oidc_issuer}:aud" = "sts.amazonaws.com"
          "${local.home_oidc_issuer}:sub" = "system:serviceaccount:video-downloader-back-end:batch"
        }
      }
    }]
  })
}

resource "aws_iam_role_policy" "password_reset" {
  name = "send-password-reset"
  role = aws_iam_role.password_reset.name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = "ses:SendEmail"
      Resource = "arn:aws:ses:ap-southeast-2:${data.aws_caller_identity.current.account_id}:identity/ruchij.com"
      Condition = {
        StringEquals = { "ses:FromAddress" = "no-reply@ruchij.com" }
      }
    }]
  })
}

resource "aws_ssm_parameter" "password_reset_role_arn" {
  name  = "/video-downloader/production/password-reset/role-arn"
  type  = "String"
  value = aws_iam_role.password_reset.arn
}
