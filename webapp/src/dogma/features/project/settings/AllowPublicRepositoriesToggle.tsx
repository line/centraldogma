import {
  AlertDialog,
  AlertDialogBody,
  AlertDialogContent,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogOverlay,
  Box,
  Button,
  Flex,
  FormControl,
  FormLabel,
  Switch,
  Text,
  useColorModeValue,
  useDisclosure,
} from '@chakra-ui/react';
import { useUpdateAllowPublicRepositoriesMutation } from 'dogma/features/api/apiSlice';
import { newNotification } from 'dogma/features/notification/notificationSlice';
import ErrorMessageParser from 'dogma/features/services/ErrorMessageParser';
import { useAppDispatch } from 'dogma/hooks';
import { useRef, useState } from 'react';

export const AllowPublicRepositoriesToggle = ({
  projectName,
  allowed,
  canEdit,
}: {
  projectName: string;
  allowed: boolean;
  canEdit: boolean;
}) => {
  const dispatch = useAppDispatch();
  const [updateAllowPublicRepositories, { isLoading }] = useUpdateAllowPublicRepositoriesMutation();
  const [pendingAllow, setPendingAllow] = useState(allowed);
  const { isOpen, onOpen, onClose } = useDisclosure();
  const cancelRef = useRef<HTMLButtonElement>(null);
  const descriptionColor = useColorModeValue('gray.600', 'gray.300');
  const action = pendingAllow ? 'Allow public repositories' : 'Disallow public repositories';

  const requestChange = () => {
    setPendingAllow(!allowed);
    onOpen();
  };

  const confirm = async () => {
    if (!isOpen || !canEdit || isLoading) {
      return;
    }

    try {
      await updateAllowPublicRepositories({ projectName, allow: pendingAllow }).unwrap();
      dispatch(
        newNotification(
          pendingAllow ? 'Public repositories allowed' : 'Public repositories disallowed',
          `Successfully updated ${projectName}`,
          'success',
        ),
      );
    } catch (error) {
      dispatch(
        newNotification('Failed to update the project setting', ErrorMessageParser.parse(error), 'error'),
      );
    } finally {
      onClose();
    }
  };

  return (
    <>
      <Box borderWidth="1px" borderRadius="lg" p={4} mb={4}>
        <FormControl>
          <Flex gap={3} alignItems="center">
            <Switch
              id="allow-public-repositories"
              colorScheme="teal"
              isChecked={allowed}
              isDisabled={!canEdit || isLoading}
              onChange={requestChange}
            />
            <FormLabel htmlFor="allow-public-repositories" mb={0} fontWeight="semibold">
              Allow public repositories
            </FormLabel>
          </Flex>
          <Box mt={2} fontSize="sm" color={descriptionColor} maxW="50ch">
            <Text>Let repository admins make their repositories public.</Text>
            {!canEdit && <Text>A project owner can change this setting.</Text>}
          </Box>
        </FormControl>
      </Box>
      <AlertDialog
        isOpen={isOpen}
        leastDestructiveRef={cancelRef}
        onClose={onClose}
        closeOnEsc={!isLoading}
        closeOnOverlayClick={!isLoading}
      >
        <AlertDialogOverlay>
          <AlertDialogContent>
            <AlertDialogHeader>{action}?</AlertDialogHeader>
            <AlertDialogBody>
              {pendingAllow
                ? 'Repository admins can then choose which repositories to make public.'
                : 'Make all public repositories private before turning off this setting.'}
            </AlertDialogBody>
            <AlertDialogFooter gap={3}>
              <Button ref={cancelRef} variant="outline" onClick={onClose} isDisabled={isLoading}>
                Cancel
              </Button>
              <Button colorScheme="teal" onClick={confirm} isDisabled={!canEdit} isLoading={isLoading}>
                {action}
              </Button>
            </AlertDialogFooter>
          </AlertDialogContent>
        </AlertDialogOverlay>
      </AlertDialog>
    </>
  );
};
