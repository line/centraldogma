import { Badge, Box, Flex, Spacer, Text, Wrap } from '@chakra-ui/react';
import { createColumnHelper } from '@tanstack/react-table';
import { DateWithTooltip } from 'dogma/common/components/DateWithTooltip';
import { CertificateWrapper } from 'dogma/features/app-identity/CertificateWrapper';
import { NewAppIdentity } from 'dogma/features/app-identity/NewAppIdentity';
import { SecretWrapper } from 'dogma/features/app-identity/SecretWrapper';
import { UserRole } from 'dogma/common/components/UserRole';
import { DataTableClientPagination } from 'dogma/common/components/table/DataTableClientPagination';
import { useGetAppIdentitiesQuery } from 'dogma/features/api/apiSlice';
import { AppIdentityDto, isToken, isCertificate } from 'dogma/features/app-identity/AppIdentity';
import { useCallback, useMemo, useState } from 'react';
import { DeactivateAppIdentity } from 'dogma/features/app-identity/DeactivateAppIdentity';
import { ActivateAppIdentity } from 'dogma/features/app-identity/ActivateAppIdentity';
import { DeleteAppIdentity } from 'dogma/features/app-identity/DeleteAppIdentity';
import { RegenerateAppIdentitySecret } from 'dogma/features/app-identity/RegenerateAppIdentitySecret';
import { Deferred } from 'dogma/common/components/Deferred';
import SettingView from 'dogma/features/settings/SettingView';
import { useAppSelector } from 'dogma/hooks';
import { ChakraLink } from 'dogma/common/components/ChakraLink';

const AppIdentityPage = () => {
  const systemAdmin = useAppSelector((state) => state.auth.user?.systemAdmin ?? false);
  // Tokens whose secret was regenerated during the current deactivation, keyed by
  // `appId@deactivationTimestamp`. Hides the regenerate action until the token is
  // deactivated again so that another regeneration does not revoke a secret being
  // distributed to the clients.
  const [regeneratedKeys, setRegeneratedKeys] = useState<Set<string>>(new Set());
  const markRegenerated = useCallback((key: string) => {
    setRegeneratedKeys((prev) => new Set(prev).add(key));
  }, []);
  const columnHelper = createColumnHelper<AppIdentityDto>();
  const columns = useMemo(
    () => [
      columnHelper.accessor((row: AppIdentityDto) => row.appId, {
        cell: (info) => {
          const identity = info.row.original;

          return (
            <Wrap align="center" spacing={1}>
              <ChakraLink
                href={`/app/settings/app-identities/${encodeURIComponent(identity.appId)}`}
                fontWeight="semibold"
                textDecoration="underline"
              >
                {identity.appId}
              </ChakraLink>
              {isToken(identity) && identity.secret && <SecretWrapper secret={identity.secret} />}
              {isCertificate(identity) && <CertificateWrapper certificateId={identity.certificateId} />}
            </Wrap>
          );
        },
        header: 'Application ID',
      }),
      columnHelper.accessor((row: AppIdentityDto) => row.type, {
        cell: (info) => (
          <Badge colorScheme={info.getValue() === 'TOKEN' ? 'purple' : 'green'}>
            {info.getValue() === 'TOKEN' ? 'Token' : 'Certificate'}
          </Badge>
        ),
        header: 'Type',
      }),
      // A system admin identity always has guest access regardless of the stored flag.
      columnHelper.accessor((row: AppIdentityDto) => row.systemAdmin || row.allowGuestAccess, {
        cell: (info) => (
          <Badge colorScheme={info.getValue() ? 'teal' : 'gray'}>
            {info.getValue() ? 'Guest access' : 'Registered only'}
          </Badge>
        ),
        header: 'Scope',
      }),
      ...(systemAdmin
        ? [
            columnHelper.accessor((row: AppIdentityDto) => row.systemAdmin, {
              cell: (info) => <UserRole role={info.getValue() ? 'System Admin' : 'User'} />,
              header: 'Level',
            }),
          ]
        : []),
      columnHelper.accessor((row: AppIdentityDto) => row.creation.user, {
        cell: (info) => <Text>{info.getValue()}</Text>,
        header: 'Created By',
      }),
      columnHelper.accessor((row: AppIdentityDto) => row.creation.timestamp, {
        cell: (info) => <DateWithTooltip date={info.getValue()} />,
        header: 'Created At',
      }),
      columnHelper.accessor((row: AppIdentityDto) => row.deactivation, {
        cell: (info) => (
          <Badge colorScheme={info.getValue() ? 'gray' : 'blue'}>
            {info.getValue() ? 'Inactive' : 'Active'}
          </Badge>
        ),
        header: 'Status',
      }),
      columnHelper.accessor((row: AppIdentityDto) => row.deactivation, {
        cell: (info) => {
          const regeneratedKey = `${info.row.original.appId}@${info.getValue()?.timestamp}`;
          return (
            <Wrap>
              <ActivateAppIdentity appId={info.row.original.appId} hidden={info.getValue() === undefined} />
              <DeactivateAppIdentity appId={info.row.original.appId} hidden={info.getValue() !== undefined} />
              <RegenerateAppIdentitySecret
                appId={info.row.original.appId}
                hidden={
                  !isToken(info.row.original) ||
                  info.getValue() === undefined ||
                  info.row.original.deletion !== undefined ||
                  regeneratedKeys.has(regeneratedKey)
                }
                onRegenerated={() => markRegenerated(regeneratedKey)}
              />
              <DeleteAppIdentity appId={info.row.original.appId} hidden={info.getValue() === undefined} />
            </Wrap>
          );
        },
        header: 'Actions',
        enableSorting: false,
      }),
    ],
    [columnHelper, systemAdmin, regeneratedKeys, markRegenerated],
  );
  const { data, error, isLoading } = useGetAppIdentitiesQuery();
  return (
    <SettingView currentTab={'Application Identities'}>
      <Deferred isLoading={isLoading} error={error}>
        {() => (
          <Box p="2">
            <Flex>
              <Spacer />
              <NewAppIdentity />
            </Flex>
            <DataTableClientPagination columns={columns} data={data || []} />
          </Box>
        )}
      </Deferred>
    </SettingView>
  );
};

export default AppIdentityPage;
