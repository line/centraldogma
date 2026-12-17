import {
  Badge,
  Box,
  Button,
  Flex,
  Heading,
  Modal,
  ModalBody,
  ModalCloseButton,
  ModalContent,
  ModalFooter,
  ModalHeader,
  ModalOverlay,
  Radio,
  RadioGroup,
  Stack,
  Table,
  TableContainer,
  Tbody,
  Td,
  Text,
  Th,
  Thead,
  Tr,
} from '@chakra-ui/react';
import { Breadcrumbs } from 'dogma/common/components/Breadcrumbs';
import { ChakraLink } from 'dogma/common/components/ChakraLink';
import { Deferred } from 'dogma/common/components/Deferred';
import { PageTitle } from 'dogma/common/components/PageTitle';
import {
  useGetAppIdentityDetailsQuery,
  useUpdateAppIdentityGuestAccessMutation,
} from 'dogma/features/api/apiSlice';
import { ActivateAppIdentity } from 'dogma/features/app-identity/ActivateAppIdentity';
import { AppIdentityDetails, isCertificate } from 'dogma/features/app-identity/AppIdentity';
import { DeactivateAppIdentity } from 'dogma/features/app-identity/DeactivateAppIdentity';
import { newNotification } from 'dogma/features/notification/notificationSlice';
import ErrorMessageParser from 'dogma/features/services/ErrorMessageParser';
import { useAppDispatch, useAppSelector } from 'dogma/hooks';
import { useRouter } from 'next/router';
import { useRef, useState } from 'react';

const AppIdentityDetailsView = ({ identity, projects, repositories }: AppIdentityDetails) => {
  const user = useAppSelector((state) => state.auth.user);
  const dispatch = useAppDispatch();
  const [pendingGuestAccess, setPendingGuestAccess] = useState<boolean | null>(null);
  const cancelRef = useRef<HTMLButtonElement>(null);
  const [updateScope, { isLoading }] = useUpdateAppIdentityGuestAccessMutation();
  const guestAccess = identity.systemAdmin || identity.allowGuestAccess;
  const canManage = !identity.deletion && (user?.systemAdmin || user?.email === identity.creation.user);
  const canEditScope = canManage && !identity.systemAdmin;
  const canSave = canEditScope && pendingGuestAccess !== null && pendingGuestAccess !== guestAccess;
  const registrations = Object.entries(projects).sort(([first], [second]) => first.localeCompare(second));
  const repositoryRoles = Object.entries(repositories)
    .flatMap(([project, roles]) => Object.entries(roles).map(([name, role]) => ({ project, name, role })))
    .sort(
      (first, second) => first.project.localeCompare(second.project) || first.name.localeCompare(second.name),
    );
  const close = () => setPendingGuestAccess(null);

  const save = async () => {
    if (!canSave || isLoading) {
      return;
    }
    try {
      await updateScope({ appId: identity.appId, allowGuestAccess: pendingGuestAccess }).unwrap();
      dispatch(newNotification('Access scope updated', identity.appId, 'success'));
      close();
    } catch (error) {
      dispatch(newNotification('Could not update access scope', ErrorMessageParser.parse(error), 'error'));
    }
  };

  return (
    <Stack spacing={5}>
      <Box>
        <Heading size="lg" overflowWrap="anywhere">
          {identity.appId}
        </Heading>
        <Flex mt={3} alignItems="center" wrap="wrap" gap={2}>
          <Badge>{isCertificate(identity) ? 'Certificate' : 'Token'}</Badge>
          <Badge colorScheme={identity.deactivation || identity.deletion ? 'gray' : 'blue'}>
            {identity.deletion ? 'Scheduled for deletion' : identity.deactivation ? 'Inactive' : 'Active'}
          </Badge>
          {identity.systemAdmin && <Badge>System admin</Badge>}
          {canManage &&
            (identity.deactivation ? (
              <ActivateAppIdentity appId={identity.appId} hidden={false} />
            ) : (
              <DeactivateAppIdentity appId={identity.appId} hidden={false} />
            ))}
        </Flex>
        <Text mt={2} fontSize="sm" overflowWrap="anywhere">
          Created by {identity.creation.user}
        </Text>
      </Box>
      <Box borderWidth="1px" borderRadius="lg" p={4}>
        <Flex alignItems="center" justifyContent="space-between" gap={3} mb={2}>
          <Heading as="h2" size="sm">
            Access scope
          </Heading>
          {canEditScope && (
            <Button size="sm" variant="outline" onClick={() => setPendingGuestAccess(guestAccess)}>
              Edit scope
            </Button>
          )}
        </Flex>
        <Text>{guestAccess ? 'Guest access' : 'Registered only'}</Text>
        {identity.systemAdmin && <Text fontSize="sm">System admin identities always have guest access.</Text>}
      </Box>
      <Box borderWidth="1px" borderRadius="lg" p={4}>
        <Heading as="h2" size="sm" mb={3}>
          Project roles
        </Heading>
        {registrations.length > 0 ? (
          <Table size="sm">
            <Thead>
              <Tr>
                <Th>Project</Th>
                <Th>Role</Th>
              </Tr>
            </Thead>
            <Tbody>
              {registrations.map(([projectName, role]) => (
                <Tr key={projectName}>
                  <Td>
                    <ChakraLink
                      href={`/app/projects/${encodeURIComponent(projectName)}`}
                      textDecoration="underline"
                    >
                      {projectName}
                    </ChakraLink>
                  </Td>
                  <Td>{role}</Td>
                </Tr>
              ))}
            </Tbody>
          </Table>
        ) : (
          <Text>No project roles assigned.</Text>
        )}
      </Box>
      <Box borderWidth="1px" borderRadius="lg" p={4}>
        <Heading as="h2" size="sm" mb={3}>
          Repository roles
        </Heading>
        {repositoryRoles.length > 0 ? (
          <TableContainer>
            <Table size="sm">
              <Thead>
                <Tr>
                  <Th>Project</Th>
                  <Th>Repository</Th>
                  <Th>Direct role</Th>
                </Tr>
              </Thead>
              <Tbody>
                {repositoryRoles.map(({ project, name, role }) => (
                  <Tr key={`${project}/${name}`}>
                    <Td>{project}</Td>
                    <Td>
                      <ChakraLink
                        href={`/app/projects/${encodeURIComponent(project)}/repos/${encodeURIComponent(name)}/tree/head`}
                        textDecoration="underline"
                      >
                        {name}
                      </ChakraLink>
                    </Td>
                    <Td>{role}</Td>
                  </Tr>
                ))}
              </Tbody>
            </Table>
          </TableContainer>
        ) : (
          <Text>No direct repository roles assigned.</Text>
        )}
      </Box>
      <Modal
        isOpen={pendingGuestAccess !== null}
        onClose={close}
        initialFocusRef={cancelRef}
        closeOnEsc={!isLoading}
        closeOnOverlayClick={!isLoading}
      >
        <ModalOverlay />
        <ModalContent>
          <ModalHeader>Edit access scope</ModalHeader>
          <ModalCloseButton isDisabled={isLoading} />
          <ModalBody>
            <RadioGroup
              colorScheme="teal"
              value={pendingGuestAccess ? 'guest' : 'registered'}
              onChange={(value) => setPendingGuestAccess(value === 'guest')}
              isDisabled={isLoading}
            >
              <Stack spacing={3}>
                <Radio value="registered">
                  <Text as="span" display="block" fontWeight="semibold">
                    Registered only
                  </Text>
                  <Text as="span" display="block" fontSize="sm">
                    Reads repositories where the app has a role.
                  </Text>
                </Radio>
                <Radio value="guest">
                  <Text as="span" display="block" fontWeight="semibold">
                    Guest access
                  </Text>
                  <Text as="span" display="block" fontSize="sm">
                    Can also read public repositories.
                  </Text>
                </Radio>
              </Stack>
            </RadioGroup>
          </ModalBody>
          <ModalFooter gap={3}>
            <Button ref={cancelRef} variant="outline" onClick={close} isDisabled={isLoading}>
              Cancel
            </Button>
            <Button colorScheme="teal" onClick={save} isDisabled={!canSave} isLoading={isLoading}>
              Save changes
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>
    </Stack>
  );
};

const AppIdentityDetailsPage = () => {
  const router = useRouter();
  const appId = typeof router.query.appId === 'string' ? router.query.appId : '';
  const { currentData, isFetching, error } = useGetAppIdentityDetailsQuery(appId, { skip: !appId });
  return (
    <>
      <PageTitle title={[appId, 'Application Identities', 'Settings']} />
      <Breadcrumbs path={router.asPath} omitIndexList={[0]} />
      <Deferred isLoading={!appId || (!currentData && isFetching)} error={error}>
        {() => currentData && <AppIdentityDetailsView key={appId} {...currentData} />}
      </Deferred>
    </>
  );
};

export default AppIdentityDetailsPage;
